package com.lutcamera.lutcamerapro.network.nikon.gps

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import androidx.core.content.ContextCompat
import com.lutcamera.lutcamerapro.network.ElevationLookup
import com.lutcamera.lutcamerapro.network.NikonPtpClient
import com.lutcamera.lutcamerapro.ui.douk.DoukPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.math.roundToInt

/**
 * Wi-Fi/PTP GPS 推送调度器。
 *
 * 与蓝牙 GPS 独立：只在 PTP 会话建立后启动。GPS 写入按位移调间隔：
 * 移动超过 30 米时 60 秒一包，静止时按推送间隔（1–60 分钟）；校时从每包拆出，
 * 连接后一次、之后每 30 分钟一次。0x2019 按 60/120/300 秒退避，
 * GPS 写入的 0x201D 及永久错误直接暂停；校时被拒只记录返回码，不阻断 GPS。
 * 连接切换时取消在途任务。
 */
class NikonPtpGpsScheduler(
    private val client: NikonPtpClient,
    private val scope: CoroutineScope,
    private val contextProvider: () -> Context?,
    private val onStatus: (Status) -> Unit = {}
) {

    enum class Phase { DISABLED, WAITING, LOCATING, SENDING, SENT, FAILED, PAUSED }

    data class Status(
        val phase: Phase = Phase.DISABLED,
        val detail: String = "未开启",
        val lastPushAt: Long = 0L,
        val lastError: String? = null,
        val failures: Int = 0,
        val lastAccuracyM: Float = 0f,
        val lastAltitudeM: Double? = null,
        val lastAltitudeSource: String = "",
        val lastClockCode: Int = 0,
        val lastFixAt: Long = 0L,
        val clockSyncEnabled: Boolean = true
    )

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status.asStateFlow()

    private val sendMutex = Mutex()
    @Volatile private var enabled = false
    @Volatile private var paused = false
    @Volatile private var intervalMinutes = 1
    @Volatile private var syncTimeEnabled = true
    @Volatile private var failures = 0
    @Volatile private var sessionEpoch = 0
    private var loop: Job? = null
    @Volatile private var lastClockSyncAt = 0L
    @Volatile private var lastSentLatitude = Double.NaN
    @Volatile private var lastSentLongitude = Double.NaN
    @Volatile private var lastSentAltitude: Double? = null
    @Volatile private var lastSentAt = 0L
    @Volatile private var nextDelayMs = 0L
    @Volatile private var forceNextPush = false

    private data class ElevationCache(val latitude: Double, val longitude: Double, val altitude: Double)
    @Volatile private var elevationCache: ElevationCache? = null

    companion object {
        private const val MOVE_THRESHOLD_M = 30f
        private const val MOVING_INTERVAL_MS = 60_000L
        private const val CLOCK_SYNC_INTERVAL_MS = 30L * 60_000L
    }

    fun setIntervalMinutes(minutes: Int) {
        val next = minutes.coerceIn(1, 60)
        if (intervalMinutes == next) return
        intervalMinutes = next
        // 正在等旧的 interval 时直接重排；正在写 PTP 就不打断，写完会按新值计算下一跳。
        if (enabled && !paused && client.isConnected.value && !sendMutex.isLocked) {
            startLoop(next * 60_000L)
        }
    }

    /** 是否允许校时：连接后一次，之后每 30 分钟一次；不再跟每包 GPS 绑定。 */
    fun setSyncTime(value: Boolean) {
        syncTimeEnabled = value
        if (!value) lastClockSyncAt = 0L
        emit(_status.value.phase, _status.value.detail)
    }

    fun setEnabled(value: Boolean) {
        enabled = value
        if (!value) {
            stop("未开启")
        } else if (client.isConnected.value) {
            lastClockSyncAt = 0L
            startNow()
        } else {
            emit(Phase.WAITING, "连接相机 Wi‑Fi 后自动推送")
        }
    }

    fun onConnected() {
        if (!enabled) {
            emit(Phase.DISABLED, "未开启")
            return
        }
        // 新会话先校一次相机时钟，后面交给 30 分钟节拍。
        lastClockSyncAt = 0L
        lastSentLatitude = Double.NaN
        lastSentLongitude = Double.NaN
        lastSentAltitude = null
        lastSentAt = 0L
        startNow()
    }

    fun onDisconnected() {
        sessionEpoch += 1
        loop?.cancel()
        loop = null
        paused = false
        failures = 0
        lastClockSyncAt = 0L
        lastSentLatitude = Double.NaN
        lastSentLongitude = Double.NaN
        lastSentAltitude = null
        lastSentAt = 0L
        nextDelayMs = 0L
        forceNextPush = false
        if (enabled) emit(Phase.WAITING, "等待相机 Wi‑Fi 连接")
        else emit(Phase.DISABLED, "未开启")
    }

    fun pushNow() {
        if (!enabled) {
            emit(Phase.DISABLED, "先在设置里打开 Wi‑Fi GPS 推送")
            return
        }
        if (!client.isConnected.value) {
            emit(Phase.WAITING, "尚未连接相机")
            return
        }
        paused = false
        failures = 0
        forceNextPush = true
        startNow()
    }

    private fun startNow() = startLoop(0L)

    private fun startLoop(initialDelayMs: Long) {
        sessionEpoch += 1
        loop?.cancel()
        paused = false
        failures = 0
        nextDelayMs = initialDelayMs.coerceAtLeast(0L)
        loop = scope.launch {
            val loopEpoch = sessionEpoch
            while (isActive && enabled && !paused && client.isConnected.value && loopEpoch == sessionEpoch) {
                if (nextDelayMs > 0L) delay(nextDelayMs)
                if (!enabled || paused || !client.isConnected.value || loopEpoch != sessionEpoch) break
                pushOnce(loopEpoch)
                // 第一包失败或暂停时，下一轮条件会在循环头退出，不再空转。
                if (!enabled || paused) break
            }
        }
    }

    private fun stop(detail: String) {
        sessionEpoch += 1
        loop?.cancel()
        loop = null
        paused = false
        failures = 0
        lastClockSyncAt = 0L
        nextDelayMs = 0L
        emit(Phase.DISABLED, detail)
    }

    private suspend fun pushOnce(expectedEpoch: Int = sessionEpoch): Boolean = sendMutex.withLock {
        if (!enabled || paused) return@withLock false
        if (!client.isConnected.value) {
            emit(Phase.WAITING, "相机已断开")
            return@withLock false
        }
        val epochAtStart = expectedEpoch

        emit(Phase.LOCATING, "正在获取手机定位…")
        val location = try {
            acquireLocation()
        } catch (e: SecurityException) {
            fail("没有定位权限，请允许 LensLink 使用位置信息", null)
            return@withLock false
        } catch (e: Exception) {
            fail("定位失败：${e.message ?: "未知错误"}", null)
            return@withLock false
        }
        if (location == null) {
            fail("暂时没有可用定位，请到开阔处再试", null)
            return@withLock false
        }
        if (epochAtStart != sessionEpoch) return@withLock false

        val altitude = resolveAltitude(location)
        val now = System.currentTimeMillis()
        val moved = distanceFromLastSent(location) >= MOVE_THRESHOLD_M
        val force = forceNextPush
        forceNextPush = false
        val duplicateWindowMs = intervalMinutes * 60_000L
        // 静止且一个推送间隔内刚成功写过、位置/海拔也没变：不重复打 PTP；手动「立即推送」除外。
        if (!force && !moved && lastSentAt > 0L && now - lastSentAt < duplicateWindowMs &&
            sameAsLastSent(location, altitude?.first)
        ) {
            nextDelayMs = stationaryDelayMs()
            emit(
                Phase.SENT,
                "位置未变化，跳过本次写入；静止时 ${stationaryLabel()}推送一次",
                lastClockCode = _status.value.lastClockCode,
                lastFixAt = location.time.takeIf { it > 0 } ?: now
            )
            return@withLock true
        }

        emit(Phase.SENDING, "定位 ${formatCoordinate(location.latitude, location.longitude)}，正在补海拔并写入相机…")
        try {
            val clockDue = syncTimeEnabled &&
                (lastClockSyncAt <= 0L || now - lastClockSyncAt >= CLOCK_SYNC_INTERVAL_MS)
            val outcome = client.pushGps(
                latitude = location.latitude,
                longitude = location.longitude,
                altitudeMeters = altitude?.first,
                epochMillis = location.time.takeIf { it > 0 } ?: now,
                syncClock = clockDue
            )
            // 只要本次尝试过校时就记节拍：被相机拒绝也等 30 分钟再试，避免每包 GPS 都撞一次。
            if (clockDue) lastClockSyncAt = now
            if (epochAtStart != sessionEpoch) return@withLock false
            if (!outcome.isOk) {
                fail(gpsFailureMessage(outcome.writeCode), outcome.writeCode)
                return@withLock false
            }
            failures = 0
            paused = false
            lastSentLatitude = location.latitude
            lastSentLongitude = location.longitude
            lastSentAltitude = altitude?.first
            lastSentAt = now
            nextDelayMs = if (moved) MOVING_INTERVAL_MS else stationaryDelayMs()
            val altitudeText = altitude?.first?.let { "·${it.roundToInt()}m" } ?: ""
            emit(
                Phase.SENT,
                "已写入 ${formatCoordinate(location.latitude, location.longitude)}$altitudeText" +
                    if (moved) "；移动中，60 秒后再写" else "；静止，${stationaryLabel()}后推送",
                lastPushAt = now,
                lastAccuracyM = location.accuracy.takeIf { it > 0f } ?: 0f,
                lastAltitudeM = altitude?.first,
                lastAltitudeSource = altitude?.second ?: "",
                lastClockCode = if (outcome.clockCode != 0) outcome.clockCode else _status.value.lastClockCode,
                lastFixAt = location.time.takeIf { it > 0 } ?: now
            )
            true
        } catch (e: NikonPtpGpsPayload.StepException) {
            fail(gpsFailureMessage(e.responseCode), e.responseCode)
            false
        } catch (e: Exception) {
            fail("GPS 写入失败：${e.message ?: "连接异常"}", null)
            false
        }
    }

    private fun distanceFromLastSent(location: Location): Float {
        if (lastSentLatitude.isNaN() || lastSentLongitude.isNaN()) return Float.MAX_VALUE
        val results = FloatArray(1)
        Location.distanceBetween(
            lastSentLatitude, lastSentLongitude, location.latitude, location.longitude, results
        )
        return results[0]
    }

    private fun sameAsLastSent(location: Location, altitude: Double?): Boolean {
        if (lastSentLatitude.isNaN() || lastSentLongitude.isNaN()) return false
        if (distanceFromLastSent(location) >= 3f) return false
        val lastAltitude = lastSentAltitude ?: return altitude == null
        if (altitude == null) return false
        return kotlin.math.abs(lastAltitude - altitude) < 2.0
    }

    private fun stationaryDelayMs(): Long =
        intervalMinutes * 60_000L

    private fun stationaryLabel(): String {
        val minutes = intervalMinutes
        return if (minutes >= 60) "1 小时" else "$minutes 分钟"
    }

    private fun gpsFailureMessage(code: Int): String = when (code) {
        0x2019 -> "相机忙，GPS 写入稍后重试（0x2019）"
        0x201D -> "相机不接受 GPS 参数（0x201D，INVALID_PARAMETER）"
        else -> "相机拒绝 GPS 写入（0x${"%04X".format(code)}）"
    }

    /**
     * PTP 路线也要把海拔写进 0x9523。网络定位常常没有 altitude，
     * 这里按与蓝牙相同的兜底：本次 fix → 在线高程（用户允许时）。
     */
    private suspend fun resolveAltitude(location: Location): Pair<Double, String>? {
        if (location.hasAltitude()) return location.altitude to "本次"
        if (!DoukPrefs.onlineElevationEnabled) return null

        // 同一地点 1.5 公里内复用，避免每分钟推送都打一次公开高程接口。
        val cached = elevationCache
        if (cached != null && withinMeters(cached.latitude, cached.longitude, location.latitude, location.longitude, 1500f)) {
            return cached.altitude to "在线高程·缓存"
        }

        val context = contextProvider() ?: return null
        return withContext(Dispatchers.IO) {
            runCatching { ElevationLookup.fetch(context, location.latitude, location.longitude) }
                .getOrNull()
                ?.let { alt ->
                    elevationCache = ElevationCache(location.latitude, location.longitude, alt)
                    alt to "在线高程"
                }
        }
    }

    private fun withinMeters(
        lat1: Double, lon1: Double, lat2: Double, lon2: Double, limit: Float
    ): Boolean {
        val results = FloatArray(1)
        Location.distanceBetween(lat1, lon1, lat2, lon2, results)
        return results[0] <= limit
    }

    private fun fail(message: String, responseCode: Int?) {
        failures += 1
        val busy = responseCode == 0x2019
        val shouldPause = when {
            // 0x2019 允许 60 → 120 → 300 秒退避，第 4 次仍忙才停。
            busy -> failures >= 4
            // 0x201D 是 INVALID_PARAMETER，不是忙；永久不支持/拒绝也直接停。
            responseCode != null -> true
            else -> failures >= 3
        }
        paused = shouldPause
        nextDelayMs = when {
            shouldPause -> 0L
            busy -> when (failures) {
                1 -> 60_000L
                2 -> 120_000L
                else -> 300_000L
            }
            else -> 60_000L
        }
        emit(
            if (shouldPause) Phase.PAUSED else Phase.FAILED,
            if (shouldPause) "$message；已暂停自动推送，重新连接或点「立即推送」可恢复" else message,
            lastError = message,
            failures = failures
        )
    }

    private suspend fun acquireLocation(): Location? = withContext(Dispatchers.IO) {
        val context = contextProvider() ?: return@withContext null
        if (!hasLocationPermission(context)) throw SecurityException("缺少定位权限")
        val manager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            ?: return@withContext null

        val providers = listOf(
            LocationManager.GPS_PROVIDER,
            LocationManager.NETWORK_PROVIDER
        ).filter { provider ->
            runCatching { manager.isProviderEnabled(provider) }.getOrDefault(false)
        }
        if (providers.isEmpty()) return@withContext null

        val latest = providers.mapNotNull { provider ->
            runCatching { manager.getLastKnownLocation(provider) }.getOrNull()
        }.maxByOrNull { it.time }
        if (latest != null && System.currentTimeMillis() - latest.time in 0..300_000L) {
            return@withContext latest
        }
        requestFreshLocation(manager, providers)
    }

    private suspend fun requestFreshLocation(
        manager: LocationManager,
        providers: List<String>
    ): Location? = suspendCancellableCoroutine { continuation ->
        val finished = java.util.concurrent.atomic.AtomicBoolean(false)
        lateinit var listener: LocationListener
        var timeout: Job? = null
        fun finish(location: Location?) {
            if (!finished.compareAndSet(false, true)) return
            timeout?.cancel()
            runCatching { manager.removeUpdates(listener) }
            continuation.resume(location)
        }
        listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                finish(location)
            }

            override fun onProviderDisabled(provider: String) {}
            override fun onProviderEnabled(provider: String) {}
            @Deprecated("Deprecated in Java")
            override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) {}
        }

        timeout = scope.launch {
            delay(3_000L)
            finish(null)
        }

        continuation.invokeOnCancellation {
            finished.set(true)
            timeout?.cancel()
            runCatching { manager.removeUpdates(listener) }
        }

        runCatching {
            providers.forEach { provider ->
                manager.requestLocationUpdates(provider, 1_000L, 0f, listener, Looper.getMainLooper())
            }
        }.onFailure {
            finish(null)
        }
    }

    private fun hasLocationPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    private fun emit(
        phase: Phase,
        detail: String,
        lastPushAt: Long = _status.value.lastPushAt,
        lastError: String? = null,
        failures: Int = this.failures,
        lastAccuracyM: Float = _status.value.lastAccuracyM,
        lastAltitudeM: Double? = _status.value.lastAltitudeM,
        lastAltitudeSource: String = _status.value.lastAltitudeSource,
        lastClockCode: Int = _status.value.lastClockCode,
        lastFixAt: Long = _status.value.lastFixAt
    ) {
        val value = Status(
            phase = phase,
            detail = detail,
            lastPushAt = lastPushAt,
            lastError = lastError,
            failures = failures,
            lastAccuracyM = lastAccuracyM,
            lastAltitudeM = lastAltitudeM,
            lastAltitudeSource = lastAltitudeSource,
            lastClockCode = lastClockCode,
            lastFixAt = lastFixAt,
            clockSyncEnabled = syncTimeEnabled
        )
        _status.value = value
        onStatus(value)
    }

    private fun formatCoordinate(latitude: Double, longitude: Double): String =
        "%.5f, %.5f".format(java.util.Locale.US, latitude, longitude)
}
