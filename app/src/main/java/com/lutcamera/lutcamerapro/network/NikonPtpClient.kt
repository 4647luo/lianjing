package com.lutcamera.lutcamerapro.network

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.SystemClock
import com.lutcamera.lutcamerapro.log.Log
import com.lutcamera.lutcamerapro.log.DoukLog
import com.lutcamera.lutcamerapro.network.nikon.ble.DoukBleKeepAliveService
import com.lutcamera.lutcamerapro.network.nikon.gps.NikonPtpGpsPayload
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

/** Nikon PTP/IP client. Camera operations stay serial; JPEG decoding runs independently. */
class NikonPtpClient {
    companion object {
        private const val TAG = "NikonPtpClient"
        const val DEFAULT_NIKON_AP_IP = "192.168.1.1"
        const val PTP_PORT = 15740
        /**
         * 从发起连接到握手完成的硬预算（毫秒）。参考尼康官方 App 的节奏：点一下必须在十几秒内
         * 拿到「成功」或明确的「失败」，不允许界面一直停在「正在连接」。超过预算按超时失败处理。
         */
        const val CONNECT_BUDGET_MS = 12_000L
        /**
         * 网络已经通了之后的预算（毫秒）。二代机（Z6II/Z7II/Z5 这一代）在 PTP/IP 初始化后
         * 会在机身上弹「是否允许连接 / 配对确认」，等的是用户走过去手动点 OK，
         * 十几秒根本不够，用同一个 12 秒窗口会把「正在等用户确认」误判成「相机没应答」。
         */
        const val PAIRING_BUDGET_MS = 90_000L
        /** 握手 ACK 单次读取上限：比快速失败窗口长，留给机身屏幕确认的时间。 */
        private const val HANDSHAKE_CONFIRM_MS = 45_000L
        /** AP 直连时机身单客户端槽回收慢，命令通道建链留 4.5 秒，不给到 8 秒。 */
        private const val SOCKET_CONNECT_TIMEOUT_MS = 4_500
        /**
         * AP 模式下 TCP 建链的自动重试次数、间隔与单次等待（参数取自实测能连上 Z6II 的
         * 同机型：单次 connect 给 12 秒，失败后等 3 秒再重建一次）。
         * 4.5 秒对 Z6II 太短：机身从「连接至智能设备」画面切到 PTP 服务、
         * 或刚释放完上一会话时，accept 会晚好几秒，4.5 秒超时看起来就是「机身没接受连接」。
         */
        private const val AP_TCP_ATTEMPTS = 2
        private const val AP_TCP_RETRY_DELAY_MS = 3_000L
        /**
         * STA 模式只给两次短重试：相机刚加入路由器/手机热点时，传输服务可能晚十几秒才监听；
         * 第一次 4.5 秒超时不等它，隔 2 秒再建一次，剩下的等待交给 DoukState 的定向重连。
         */
        private const val STA_TCP_ATTEMPTS = 2
        private const val STA_TCP_RETRY_DELAY_MS = 2_000L
        private const val AP_SOCKET_CONNECT_TIMEOUT_MS = 12_000
        /** AP 模式的建链预算：2 次 × 12 秒 + 3 秒间隔，再留一点余量。 */
        private const val AP_CONNECT_BUDGET_MS = 32_000L
        private const val EVENT_CONNECT_TIMEOUT_MS = 2_500
        private const val HANDSHAKE_SO_TIMEOUT_MS = 4_000
        /** 单条命令的默认 socket 超时，也是 probeCommandAlive 结束后恢复的值。 */
        private const val DEFAULT_OP_TIMEOUT_MS = 30_000L
        /**
         * 查询类命令（读属性描述 / 枚举对象 / 取缩略图）的超时。
         * 机身热点模式下这几条要遍历存储卡，照片多的时候一条能跑十几秒；
         * 给 12 秒只会得到一片「Read timed out」，用户看到的就是「连上了但图库全不能用」。
         */
        private const val QUERY_OP_TIMEOUT_MS = 45_000L
        /**
         * 单条属性描述 / 属性值读取的超时。这几条只是「补一次界面档位」，
         * 机身忙时不值得占用单线程命令队列 45 秒；放弃本条，下一轮再补。
         */
        private const val PROP_QUERY_TIMEOUT_MS = 8_000L
        /**
         * 这些操作超时只让本次失败，绝不当成掉线：
         * 相机正在写卡或遍历存储，慢是常态，掐掉会话反而把后续所有功能一起废掉。
         */
        private val SOFT_TIMEOUT_OPS = setOf(
            0x1004, // GetStorageIDs
            0x1005, // GetStorageInfo
            0x1006, // GetNumObjects
            0x1007, // GetObjectHandles
            0x1008, // GetObjectInfo
            0x100a, // GetThumb
            0x9209, // Nikon GetVendorStorageIDs
            0x9434, // Nikon GetObjectsMetaData
            0x1014, // GetDevicePropDesc
            0x1015, // GetDevicePropValue
            0x90c4  // 尼康大缩略图
        )
        /**
         * 命令通道 TCP 建链成功后、发 Init_Command_Request 之前必须停一下（毫秒）。
         * 机身热点侧的 accept 队列要等 TCP 三次握手稳定后才把这条连接交给 PTP/IP 服务线程，
         * 立刻灌 Init 会被当作半开连接丢掉，表现就是「端口连上了但机身没反应」。
         */
        private const val SETTLE_AFTER_TCP_MS = 350L
        private val OP_NIKON_DEVICE_READY = 0x90C8.toShort()
        val defaultInstance = NikonPtpClient()
    }
    enum class ConnectionMode { CAMERA_AP, PHONE_HOTSPOT, ROUTER }
    data class LiveMetrics(val receiveFps: Double = 0.0, val decodeFps: Double = 0.0,
        val jpegKB: Double = 0.0, val payloadMBps: Double = 0.0,
        val requestMs: Double = 0.0, val decodeMs: Double = 0.0,
        val width: Int = 0, val height: Int = 0, val skipped: Long = 0)
    data class PropDesc(val dataType: Int, val writable: Boolean, val currentRaw: Long,
        val enumValues: LongArray, val rangeMin: Long, val rangeMax: Long, val rangeStep: Long) {
        val isEnum get() = enumValues.isNotEmpty()
    }
    interface NikonEventListener {
        fun onConnected() {}
        fun onDisconnected(reason: String) {}
        fun onLog(msg: String) {}
        fun onPhotoReceived(fileName: String, jpegBytes: ByteArray) {}
        suspend fun onAutoJpegReceived(fileName: String, jpegBytes: ByteArray) { onPhotoReceived(fileName, jpegBytes) }
        /** 新拍的是 RAW（NEF/NRW/DNG）：不走 JPG 处理流水线，直接原样落盘。 */
        suspend fun onAutoRawReceived(fileName: String, rawBytes: ByteArray) {}
        /** 新拍的是视频：不在事件线程里读整段进内存，交给调用方按 handle 流式落盘。 */
        suspend fun onAutoVideoReceived(fileName: String, handle: Int) {}
        fun onTransferStatus(message: String) {}
        fun onLiveViewFrame(bitmap: Bitmap) {}
        /**
         * 相机新拍了一张（事件 0xC101 / 0x4002 带出的句柄）。
         * 这个句柄不会出现在 GetObjectHandles 的结果里，图库只能靠这个通知补进去。
         */
        fun onNewPhotoHandle(handle: Int) {}
    }
    private class Connection(
        val command: Socket,
        events: Socket,
        val trace: NikonTrace?,
        /** 建链时用的网络与目标地址，事件通道断了要用同样的路由重开。 */
        val network: Network? = null,
        val remote: InetSocketAddress? = null
    ) {
        /** 事件通道可被重开替换，读线程每轮都重新取。 */
        @Volatile var events: Socket = events
        /** 事件通道是否握手成功。失败时降级为「无事件模式」：命令通道照常读图、下载。 */
        @Volatile var eventsAvailable: Boolean = true
        /** 相机在 Init_Command_Ack 里给的会话号，重开事件通道要带上同一个。 */
        @Volatile var sessionId: Int = 0
        /** 握手拿到机身型号后填入；未填时按通用档案处理。 */
        @Volatile var protocol: NikonProtocolProfile = NikonProtocols.GENERIC
        val label = UUID.randomUUID().toString().take(8)
        fun record(channel: String): (String, ByteArray) -> Unit = { direction, bytes -> trace?.packet("$label/$channel", direction, bytes) }
        fun send(socket: Socket, channel: String, bytes: ByteArray) {
            record(channel)("TX_ATTEMPT", bytes)
            socket.outputStream.write(bytes)
            record(channel)("TX_WRITTEN", bytes)
        }
        val photos = Channel<Int>(32)
        val pendingPhotos = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
        val deliveredPhotos = LinkedHashSet<Int>()
        var pollEvents = false
        val mutex = Mutex()
        var transaction = 1
        @Volatile var restricted = false
        /** 受限的具体形态：电脑会话还是待配对，见 [PtpIpWire.RestrictedKind]。 */
        @Volatile var restrictedKind: PtpIpWire.RestrictedKind = PtpIpWire.RestrictedKind.NONE
        /**
         * 正在拆这条会话。置位后，已经发出去的事务在下一个读分片前立刻抛错退出，
         * 把 mutex 让给 CloseSession —— 否则一条 30 秒的属性查询会把断开卡死，
         * 机身迟迟收不到 CloseSession，紧接着的重连就吃 Init_Fail 1。
         */
        @Volatile var closing = false
        /**
         * 会话是否已经走完 Init/OpenSession/GetDeviceInfo。
         * connection 在 TCP 建链后就发布，但此时握手还没完成；图库缩略图等外部调用
         * 如果抢在这时发 0x90C4，会插进握手包之间，把相机握手搅坏。
         */
        @Volatile var opened = false
        /** 机身是否公布 0x952B（PC 主机注册预备）。只有「连接至 PC」向导态才为 true。 */
        @Volatile var hostRegistration = false
        /** GetDeviceInfo 上报的命令码，供 GPS/诊断能力判定。 */
        @Volatile var operations: Set<Int> = emptySet()
        fun close() {
            photos.close()
            trace?.note("$label CLOSE sockets")
            // 先 shutdown 再 close：socket 里还有未读数据时直接 close() 会发 RST，
            // 机身把这次会话记成「异常中断」留在槽里，紧接着的重连就吃 Init_Fail 1/2。
            // 发 FIN 让它按正常断链收尾，会话槽回收得快得多。
            runCatching { command.shutdownOutput() }
            runCatching { command.shutdownInput() }
            runCatching { command.close() }
            runCatching { events.close() }
        }
    }
    private class CameraResponse(val code: Int) : IOException("相机返回 0x${code.toString(16)}")
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    /** 本次会话的连接模式：0x952B 主机注册只在 AP 直连时允许，靠这个字段判定。 */
    @Volatile private var sessionMode: ConnectionMode = ConnectionMode.CAMERA_AP
    @Volatile private var connection: Connection? = null
    private val lifecycle = Any()
    private var generation = 0L
    val sessionVersion: Long get() = synchronized(lifecycle) { generation }
    val canControlCamera: Boolean get() = connection?.let { !it.restricted } ?: false
    /** 相机在 GetDeviceInfo 里是否公布了 GPS 两条命令；只用于诊断，不阻断尝试。 */
    val advertisesGpsPush: Boolean
        get() = connection?.let { c ->
            val ops = c.operations
            ops.isEmpty() || (0x952a in ops && 0x9523 in ops)
        } ?: false

    /**
     * Wi-Fi/PTP 路线写手机定位。
     *
     * 官方 GPS 路径只有 0x9523 真负载；旧版每次先发 41 字节全零包，在 Z50II 上稳定回
     * 0x201D（INVALID_PARAMETER），白耗一条 PTP 事务。现在只在真正写位置时发一包；
     * 校时由调度器拆成连接后一次、之后每 30 分钟一次，不再跟每包 GPS 绑定。
     * 不发送 0x952B：那是导入回执，不是 GPS。
     */
    suspend fun pushGps(
        latitude: Double,
        longitude: Double,
        altitudeMeters: Double?,
        epochMillis: Long = System.currentTimeMillis(),
        zoneOffsetHours: Int = NikonPtpGpsPayload.defaultZoneOffsetHours(),
        syncClock: Boolean = true
    ): NikonPtpGpsPayload.Outcome {
        val c = connection ?: throw IOException("尚未连接相机")
        if (c.restricted) throw IOException("相机当前为受限会话，GPS 推送不可用")

        appContext?.let {
            DoukBleKeepAliveService.holdBriefWakeLock(it, 90_000L, "PTP GPS 推送")
        }

        // 0 表示本次按调度跳过校时，不是相机返回码。校时被拒不等于 GPS 不可用：
        // 机身可能不支持/当前会话不允许写时钟，但 0x9523 仍应继续尝试。
        val clockCode = if (syncClock) {
            val clock = NikonPtpGpsPayload.clock(epochMillis, zoneOffsetHours)
            val code = operation(0x952a, data = clock, expected = c, timeoutMs = 8_000L).response.code
            if (code != 0x2001) {
                DoukLog.w(
                    "NikonPtp", "GPS_CLOCK_REJECTED",
                    "code" to "0x${"%04X".format(code)}"
                )
            }
            code
        } else 0

        val payload = NikonPtpGpsPayload.gps(latitude, longitude, altitudeMeters, epochMillis)
        val writeCode = operation(0x9523, data = payload, expected = c, timeoutMs = 8_000L).response.code
        DoukLog.i("NikonPtp", "GPS_PUSH",
            "clock" to if (syncClock) "0x%04X".format(clockCode) else "SKIP",
            "reset" to "SKIP",
            "write" to "0x%04X".format(writeCode),
            "bytes" to payload.size,
            "advertised" to advertisesGpsPush)
        return NikonPtpGpsPayload.Outcome(clockCode, 0, writeCode, payload)
    }
    @Volatile var autoTransferJpeg = false
    /** 自动回传的格式筛选：总开关打开后仍按设置决定收 JPG / RAW / 视频。 */
    @Volatile var autoTransferJpegFormat = true
    @Volatile var autoTransferRawFormat = true
    @Volatile var autoTransferVideo = false
    /**
     * 空闲保活间隔。固定 15 秒，只发 0x1001 这类只读心跳，不写相机菜单。
     * 0.0.143 起取消「Wi‑Fi 下压到 6 秒」的老做法：那是把相机反复唤醒的元凶。
     */
    @Volatile var keepAliveIntervalMs: Long = 15_000L
    /**
     * 是否允许接管相机（0x9435/0x90C2）：false 时取景只发 0x9201，
     * 机身屏幕继续显示画面，也不出「已连接至智能设备」；由监看里的「接管相机」开关控制。
     */
    @Volatile var takeoverHostControl: Boolean = false
    /**
     * 传感器像素尺寸：0x9205 ChangeAfArea 要的是传感器坐标，不是取景 JPEG 坐标。
     * 连上后按机身型号查表，查不到就按 6000×4000 估算（D7200 级别，偏差可接受）。
     */
    @Volatile private var sensorWidthPx: Int = 6000
    @Volatile private var sensorHeightPx: Int = 4000

    /** 机身型号 → 传感器分辨率（用于 ChangeAfArea 坐标换算） */
    private fun sensorSizeForModel(model: String): Pair<Int, Int> {
        val m = model.uppercase().replace(" ", "")
        return when {
            m.contains("Z9") || m.contains("Z8") || m.contains("Z7") -> 8256 to 5504
            m.contains("Z50") || m.contains("Z30") || m.contains("ZFC") -> 5568 to 3712
            m.contains("Z6") -> 6048 to 4024
            m.contains("Z5") -> 6016 to 4016
            m.contains("Z") -> 6048 to 4024
            m.contains("D850") || m.contains("D500") || m.contains("D7500") -> 5568 to 3712
            m.contains("D7") || m.contains("D6") -> 6000 to 4000
            else -> 6000 to 4000
        }
    }
    private var watchJob: Job? = null
    private var liveViewJob: Job? = null
    private val liveControl = Mutex()
    private var activeListener: NikonEventListener? = null
    /** 读图库期间暂停 0x90C7 轮询，避免尼康把枚举事务取消（0x201F） */
    @Volatile private var storageBusy = false
    private val _isConnected = MutableStateFlow(false)
    val isConnected = _isConnected.asStateFlow()

    /** 会话对象是否还挂着：UI 的 isConnected 可能因事件通道抖动变 false，这里才是真实存活。 */
    val hasConnection: Boolean get() = synchronized(lifecycle) { connection != null }
    private val _isLiveViewActive = MutableStateFlow(false)
    val isLiveViewActive = _isLiveViewActive.asStateFlow()
    /** 用户是否还想要取景；控制操作临时停帧后只在为 true 时自动恢复。 */
    @Volatile private var liveViewRequested = false
    /** 连续超时次数：单次读超时可能只是相机忙，连续 3 次才判定会话真的坏了。 */
    private var ioTimeoutStreak = 0
    private val _liveViewBitmap = MutableStateFlow<Bitmap?>(null)
    val liveViewBitmap = _liveViewBitmap.asStateFlow()
    private val _metrics = MutableStateFlow(LiveMetrics())
    val metrics = _metrics.asStateFlow()
    private val _connectionStage = MutableStateFlow("未连接")
    val connectionStage = _connectionStage.asStateFlow()
    private val _cameraLabel = MutableStateFlow("")
    val cameraLabel = _cameraLabel.asStateFlow()

    /**
     * 当前会话采用的协议档案。连上后按机身型号解析，未登记机型自动落到通用档案；
     * 断开后回到通用，避免上一台机型的特例影响下一台。
     */
    private val _protocol = MutableStateFlow(NikonProtocols.GENERIC)
    val protocol = _protocol.asStateFlow()
    // 相机只给「待配对」最小能力集时置 true：这不是连接失败，而是还没完成机身配对
    private val _pairingRequired = MutableStateFlow(false)
    val pairingRequired = _pairingRequired.asStateFlow()
    /**
     * 相机处于「连接至计算机」模式：机身把控制权交给了电脑端（Camera Control Pro / NX Tether）。
     * 这种会话能读到图库，但控制类命令会被拒，而且电脑端会抢事件通道。
     * 与「待配对」区分开，否则会误导用户去点配对。
     */
    private val _hostBusy = MutableStateFlow(false)
    val hostBusy = _hostBusy.asStateFlow()
    /** 当前会话计划：智能设备 / 电脑受限。连接成功后按相机真实操作码回写“实测角色”。 */
    private val _sessionPlan = MutableStateFlow<NikonSessionPlan?>(null)
    val sessionPlan = _sessionPlan.asStateFlow()
    /** 当前是否处于「能读图、不能控制」的 Computer 受限会话。 */
    private val _restrictedSession = MutableStateFlow(false)
    val restrictedSession = _restrictedSession.asStateFlow()
    @Volatile var lastResponseCode = 0
        private set
    /** 最近一次属性写入是否经过回读校验（true=机身当前值确实变了） */
    @Volatile var lastWriteVerified = false
        private set
    private var cameraIdentity = ""
    private var preferences: android.content.SharedPreferences? = null
    private var appContext: Context? = null
    /**
     * 会话期间持有的 Wi‑Fi 锁：机身把 TCP 会话当作心跳，Wi‑Fi 射频一休眠就会被判成掉线。
     * 屏幕熄灭后系统会让 Wi‑Fi 射频休眠，机身那边却把 TCP 会话当成还活着；
     * 等用户再回来时重连，机身还在服务那个「假存活」的旧会话，表现为必须
     * 开关一次手机 Wi‑Fi 才能连上。锁住射频可避免这个死循环。
     */
    private var wifiLock: WifiManager.WifiLock? = null
    @Volatile private var wifiLockLowLatency = false
    @Volatile private var wifiBoostUsers = 0
    /** 设备页关掉省电模式时置 true：会话期间始终用 LOW_LATENCY，不随取景结束降回 FULL。 */
    @Volatile private var performanceMode = false

    /** 省电/性能模式切换：已连接时立即升降 Wi‑Fi 锁，下次连接同样生效。 */
    @Synchronized
    fun setPerformanceMode(enabled: Boolean) {
        val changed = performanceMode != enabled
        performanceMode = enabled
        if (changed && !wifiLockReleased && wifiLock != null) {
            acquireWifiLock(lowLatency = enabled || wifiBoostUsers > 0)
        }
        DoukLog.i("NikonPtp", "PERFORMANCE_MODE", "enabled" to enabled, "changed" to changed)
    }
    /** 会话已释放后，迟到的取景/传输 finally 不能再把 Wi‑Fi 锁重新拿起来。 */
    @Volatile private var wifiLockReleased = true

    /**
     * 默认只拿 WIFI_MODE_FULL，让射频在空闲时能进省电；只有取景 / 大文件传输
     * 期间才临时升级到 LOW_LATENCY，退出后立刻降回 FULL。
     */
    @Synchronized
    private fun acquireWifiLock(lowLatency: Boolean = false) {
        val ctx = appContext ?: return
        val useLowLatency = lowLatency || performanceMode
        runCatching {
            val wm = ctx.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
            if (wifiLock != null && wifiLockLowLatency != useLowLatency) {
                runCatching { wifiLock?.takeIf { it.isHeld }?.release() }
                wifiLock = null
            }
            val lock = wifiLock ?: wm.createWifiLock(
                if (useLowLatency) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                else WifiManager.WIFI_MODE_FULL,
                if (useLowLatency) "LensLink:ptp:live" else "LensLink:ptp:idle"
            ).also {
                wifiLock = it
                wifiLockLowLatency = useLowLatency
            }
            if (!lock.isHeld) lock.acquire()
            wifiLockReleased = false
            DoukLog.i("NikonPtp", "WIFI_LOCK",
                "held" to lock.isHeld,
                "mode" to if (useLowLatency) "LOW_LATENCY" else "FULL",
                "performance" to performanceMode)
        }.onFailure { DoukLog.w("NikonPtp", "WIFI_LOCK_FAIL", "error" to (it.message ?: it::class.java.simpleName)) }
    }

    /** 取景 / 原图传输开始：计数式升级，避免两路同时退出时把另一路也降下去。 */
    @Synchronized
    private fun beginWifiBoost(reason: String) {
        wifiBoostUsers += 1
        acquireWifiLock(lowLatency = true)
        DoukLog.i("NikonPtp", "WIFI_BOOST_BEGIN", "reason" to reason, "users" to wifiBoostUsers)
    }

    @Synchronized
    private fun endWifiBoost(reason: String) {
        wifiBoostUsers = (wifiBoostUsers - 1).coerceAtLeast(0)
        if (wifiLockReleased) {
            DoukLog.i("NikonPtp", "WIFI_BOOST_END_SKIPPED", "reason" to reason)
            return
        }
        if (wifiBoostUsers == 0) acquireWifiLock(lowLatency = false)
        DoukLog.i("NikonPtp", "WIFI_BOOST_END", "reason" to reason, "users" to wifiBoostUsers)
    }

    @Synchronized
    private fun releaseWifiLock() {
        runCatching { wifiLock?.takeIf { it.isHeld }?.release() }
        wifiLock = null
        wifiLockLowLatency = false
        wifiBoostUsers = 0
        wifiLockReleased = true
        DoukLog.i("NikonPtp", "WIFI_LOCK", "released" to true)
    }
    private var hostGuid = UUID.randomUUID()
    private var trace: NikonTrace? = null
    @Synchronized private fun recorder(context: Context): NikonTrace {
        return trace ?: NikonTrace(java.io.File(context.filesDir, "nikon-traces")).also { trace = it }
    }
    private fun environment(context: Context): String = buildString {
        appendLine("Android=${android.os.Build.VERSION.RELEASE} SDK=${android.os.Build.VERSION.SDK_INT} phone=${android.os.Build.MANUFACTURER}/${android.os.Build.MODEL}")
        appendLine("App=${context.packageName} version=${runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull()}")
        appendLine("cameraModel=${_cameraLabel.value.ifBlank { "未连接 / 未上报" }}")
        appendLine("connectionMode=${sessionMode.name}")
        appendLine("protocol=${_protocol.value.id}/${_protocol.value.label}")
        appendLine("connectionStage=${_connectionStage.value}")
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        appendLine("defaultNetwork=${cm.activeNetwork} processBoundNetwork=${cm.boundNetworkForProcess}")
        runCatching { cm.allNetworks.forEach { network ->
            appendLine("network=$network capabilities=${cm.getNetworkCapabilities(network)} links=${cm.getLinkProperties(network)}")
        } }.onFailure { appendLine("networkSnapshotError=$it") }
        runCatching { java.net.NetworkInterface.getNetworkInterfaces()?.toList()?.forEach { iface ->
            appendLine("interface=${iface.name} up=${iface.isUp} addresses=${iface.interfaceAddresses.joinToString()}")
        } }.onFailure { appendLine("interfaceSnapshotError=$it") }
    }
    fun exportDiagnostics(context: Context, output: java.io.OutputStream) {
        val log = recorder(context)
        log.note("EXPORT stage=${_connectionStage.value} mode/session=$generation")
        log.export(output, environment(context))
    }
    fun recordDiagnostic(message: String) { trace?.note("APP $message") }

    fun restorePairingIdentity(context: Context, archive: InputStream): String {
        if (connection != null) throw IOException("请先断开相机连接")
        val recovered = NikonIdentityRecovery.fromArchive(archive)
        val saved = context.applicationContext.getSharedPreferences("nikon_transport", Context.MODE_PRIVATE)
        saved.edit().putString("hostGuid", recovered.toString()).apply()
        if (saved.getString("hostGuid", null) != recovered.toString()) throw IOException("配对身份未能保存")
        hostGuid = recovered
        recorder(context).note("PAIRING_IDENTITY_RESTORED fingerprint=${recovered.toString().take(8)}")
        return recovered.toString().take(8)
    }

    /**
     * 换一个全新的配对身份，等于让相机认为「这台手机从没连过」。
     *
     * 相机回 InitFail 1 表示机身不认当前 GUID（重装、清数据或换过配置之后最常见）。
     * 拿不到旧日志时，这条路径比反复重试有效：新 GUID 会让机身重新弹一次配对确认。
     */
    fun resetPairingIdentity(context: Context): String {
        if (connection != null) throw IOException("请先断开相机连接")
        val saved = context.applicationContext.getSharedPreferences("nikon_transport", Context.MODE_PRIVATE)
        val fresh = UUID.randomUUID()
        saved.edit().putString("hostGuid", fresh.toString()).apply()
        if (saved.getString("hostGuid", null) != fresh.toString()) throw IOException("新配对身份未能保存")
        hostGuid = fresh
        recorder(context).note("PAIRING_IDENTITY_RESET fingerprint=${fresh.toString().take(8)}")
        DoukLog.w("NikonPtp", "IDENTITY_RESET", "fingerprint" to fresh.toString().take(8))
        return fresh.toString().take(8)
    }

    fun startNikonWiWatch(context: Context? = null, cameraIp: String = DEFAULT_NIKON_AP_IP,
        listener: NikonEventListener? = null, mode: ConnectionMode = ConnectionMode.CAMERA_AP,
        session: NikonSessionPlan? = null) {
        stopNikonWatch()
        sessionMode = mode
        val plannedSession = session ?: NikonSessionPlan.smartDevice("未识别机型，默认智能设备会话")
        _sessionPlan.value = plannedSession
        _restrictedSession.value = false
        val token = synchronized(lifecycle) { activeListener = listener; generation }
        preferences = context?.applicationContext?.getSharedPreferences("nikon_transport", Context.MODE_PRIVATE)
        appContext = context?.applicationContext
        // 性能模式从握手第一秒就锁住低延迟射频，避免手机 Wi‑Fi 正处于休眠，
        // 相机回了包、手机却要等射频唤醒，表现成“连接要等一会儿才成功”。
        if (performanceMode) acquireWifiLock(lowLatency = true)
        appContext?.let {
            // 握手 / 配对确认窗口只拿 120 秒短锁；不再让前台服务整场续 15 分钟。
            DoukBleKeepAliveService.holdBriefWakeLock(it, 120_000L, "PTP 连接握手")
        }
        hostGuid = runCatching { UUID.fromString(preferences?.getString("hostGuid", null)) }.getOrElse {
            UUID.randomUUID().also { preferences?.edit()?.putString("hostGuid", it.toString())?.apply() }
        }
        _metrics.value = LiveMetrics()
        // 新一次连接先清掉上一轮的待配对 / 电脑占用标记
        _pairingRequired.value = false
        pairingDone = false
        _hostBusy.value = false
        // 身份 GUID 决定相机「已配对设备」里记几条：重装/清数据会换新身份，旧记录会一直留在相机上
        DoukLog.i("NikonPtp", "IDENTITY", "hostGuid" to hostGuid.toString(), "mode" to mode, "target" to cameraIp)
        watchJob = scope.launch {
            var own: Connection? = null
            // 两段预算：前段只负责「网络能不能通」（12 秒快速失败）；一旦命令端口连上，
            // 说明问题不在网络上，剩下的握手要留给用户在相机屏幕上点确认，换成 90 秒窗口。
            var budgetStartedAt = SystemClock.elapsedRealtime()
            var budgetMs = if (mode == ConnectionMode.CAMERA_AP) AP_CONNECT_BUDGET_MS else CONNECT_BUDGET_MS
            fun remainingBudgetMs(): Long = budgetMs - (SystemClock.elapsedRealtime() - budgetStartedAt)
            fun ensureBudget(stage: String) {
                if (remainingBudgetMs() <= 0L) throw SocketTimeoutException(
                    "连接超时：$stage 阶段用完了 ${budgetMs / 1000} 秒预算，相机没有应答"
                )
            }
            fun budgetCap(defaultMs: Long): Long {
                val left = remainingBudgetMs()
                return if (left <= 0L) 1L else minOf(defaultMs, left)
            }
            // VPN 存在时，进程默认网络会被 tun 接管；socket 级绑定在部分 ROM 上会被忽略。
            // 这里把「进程默认网络 = 相机 Wi-Fi」保持到握手完成，再恢复，覆盖建 socket 和 connect 两段。
            val cm = context?.applicationContext
                ?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val vpnNow = vpnActive(context)
            var processBound = false
            try {
                context?.let { recorder(it).note("BEGIN mode=$mode target=$cameraIp:$PTP_PORT generation=$token session=${plannedSession.role.name} reason=${plannedSession.reason}\n${environment(it)}") }
                DoukLog.i("NikonPtp", "CONNECT_BEGIN", "mode" to mode, "target" to "$cameraIp:$PTP_PORT",
                    "session" to plannedSession.role.name, "initiator" to plannedSession.initiatorName,
                    "reason" to plannedSession.reason)
                if (vpnActive(context)) {
                    DoukLog.w("NikonPtp", "VPN_ACTIVE", "target" to cameraIp)
                    listener?.onLog("检测到 VPN / 代理正在接管网络，相机热点的包可能发不出去；连不上请先关闭 VPN，或把「连镜」加入该 VPN 的分应用直连名单")
                }
                require(cameraIp.matches(Regex("[0-9]{1,3}(\\.[0-9]{1,3}){3}")) &&
                    cameraIp.split('.').all { it.toInt() in 0..255 }) { "请输入相机的 IPv4 地址" }
                // AP 直连时**不做任何 15740 端口探测**。
                // 尼康机身 15740 只留一个客户端槽：探测用的「建链即关」会被相机记成一次
                // 失败连接（机身屏幕弹「连接失败」），紧接着的正式握手 SYN 会被直接丢弃，
                // 诊断日志里的形态就是 PREFLIGHT_OK 之后紧跟 4.5s SocketTimeoutException。
                // 地址只按「用户填的 / Wi‑Fi 网关 / 已知 IP」推断，真正的连接机会留给 PTP/IP。
                // AP 直连的地址优先级（手动 > 记忆 > 默认 192.168.1.1）在 DoukState.connectSafely 里
                // 已经解析完，这里只照用，不再改写成固定地址：旧逻辑会把用户手动填的其它网段地址
                // 直接吃掉（例如 192.168.122.1 被改成 192.168.1.1），和流程图定的规则冲突。
                val targetIp = cameraIp
                if (mode == ConnectionMode.CAMERA_AP) {
                    DoukLog.i("NikonPtp", "AP_TARGET", "ip" to targetIp,
                        "note" to "手动 > 记忆 > 默认，全程不做 15740 探测")
                }
                // AP 直连时，手机接入相机热点后 DHCP 常要 2–5 秒才给 IP（这段时间本机是 169.254.x），
                // 立刻 connect 会秒失败，用户看到的就是「刚连上 Wi‑Fi 就连不上相机」。
                // 先等本机真正落到相机网段再建链，最多等 6 秒，超时也继续按当前路由试。
                if (mode == ConnectionMode.CAMERA_AP && context != null) {
                    var waitedMs = 0
                    while (waitedMs < 6000 &&
                        runCatching { CameraLanProbe.localIpForSubnet(targetIp) }.getOrNull() == null
                    ) {
                        if (waitedMs == 0) {
                            DoukLog.w("NikonPtp", "DHCP_WAIT", "target" to targetIp,
                                "nets" to CameraLanProbe.localNetworkSummary())
                            listener?.onLog("已接入相机热点，等手机拿到这个网段的地址（DHCP）…")
                        }
                        delay(300)
                        waitedMs += 300
                    }
                    when {
                        waitedMs >= 6000 -> {
                            DoukLog.w("NikonPtp", "DHCP_NOT_READY", "target" to targetIp,
                                "nets" to CameraLanProbe.localNetworkSummary())
                            listener?.onLog("6 秒内没拿到相机网段的 IP，继续按当前路由尝试")
                        }
                        waitedMs > 0 -> DoukLog.i("NikonPtp", "DHCP_READY", "waitedMs" to waitedMs)
                    }
                }
                val address = InetAddress.getByName(targetIp)
                // 选路交给 CameraRouteResolver：现成网络优先，再 requestNetwork 兜底，
                // 最后把 source 地址钉到相机网段（鸿蒙上 per-network socket 不保证生效）。
                suspend fun resolveRoute(): CameraRouteResolver.Route =
                    context?.let { CameraRouteResolver.resolve(it, targetIp) }
                        ?: CameraRouteResolver.Route(
                            network = null,
                            pinnedLocalIp = null,
                            source = CameraRouteResolver.Route.Source.DEFAULT,
                            validated = false,
                            localNets = CameraLanProbe.localNetworkSummary()
                        )
                var route = resolveRoute()
                if (mode == ConnectionMode.CAMERA_AP && route.validated) {
                    listener?.onLog("当前 Wi-Fi 能访问互联网，可能是家用路由器。相机热点模式请先连接机身显示的 Wi-Fi，再连接相机地址。")
                    trace?.note("AP_NETWORK_WARNING ${route.describe()} target=$targetIp may be a router")
                }
                // 开着 VPN / 双网加速时，即使 socketFactory 指定了 Wi-Fi 网络，部分 ROM 仍会把包
                // 塞进 tun 网卡（日志里本机出口会显示 172.17.x.x）。这里把「进程默认网络」临时指向
                // 相机 Wi-Fi，并保持到握手结束才恢复（只覆盖建 socket + connect 这两段）。
                val needProcessBind = route.network != null && cm != null && vpnNow
                if (needProcessBind) {
                    val ok = runCatching { cm?.bindProcessToNetwork(route.network) }.getOrNull() == true
                    processBound = ok
                    DoukLog.i("NikonPtp", "PROCESS_BIND", "target" to targetIp, "ok" to ok)
                }
                // 建链阶段带自动重试，语义对齐 AP 直连的实测表现：
                // 失败就把这一轮的 socket 全丢掉（相机侧会释放这个客户端槽），重新选路，
                // 等 1 秒再建一次，最多 3 次。机身在「上一次会话刚结束 / 正在从连接向导
                // 退回」时，前几个 SYN 是会被静默丢的，单发一次必然报 4.5 秒超时。
                var connected: Connection? = null
                var lastTcpError: Exception? = null
                val tcpAttempts = if (mode == ConnectionMode.CAMERA_AP) AP_TCP_ATTEMPTS else STA_TCP_ATTEMPTS
                for (tcpAttempt in 1..tcpAttempts) {
                    if (tcpAttempt > 1) {
                        delay(if (mode == ConnectionMode.CAMERA_AP) AP_TCP_RETRY_DELAY_MS else STA_TCP_RETRY_DELAY_MS)
                        route = resolveRoute()
                        DoukLog.i("NikonPtp", "TCP_RETRY", "target" to "$targetIp:$PTP_PORT",
                            "attempt" to tcpAttempt, "max" to tcpAttempts, "route" to route.describe())
                        listener?.onLog("机身上一轮连接槽还没释放，第 ${tcpAttempt}/$tcpAttempts 次重新建链…")
                    }
                    val commandSocket = openCameraSocket(route.network)
                    val eventSocket = openCameraSocket(route.network)
                    route.pinnedLocalIp?.let { ip ->
                        runCatching { commandSocket.bind(InetSocketAddress(ip, 0)) }
                            .onFailure { DoukLog.w("NikonPtp", "PIN_FAIL", "socket" to "command", "ip" to ip, "error" to (it.message ?: it::class.java.simpleName)) }
                        runCatching { eventSocket.bind(InetSocketAddress(ip, 0)) }
                            .onFailure { DoukLog.w("NikonPtp", "PIN_FAIL", "socket" to "event", "ip" to ip, "error" to (it.message ?: it::class.java.simpleName)) }
                    }
                    DoukLog.i("NikonPtp", "NET_ROUTE", "target" to targetIp, "route" to route.describe(),
                        "attempt" to tcpAttempt)
                    if (route.source == CameraRouteResolver.Route.Source.REQUESTED_NETWORK) {
                        DoukLog.i("NikonPtp", "NET_REQUESTED", "target" to targetIp, "granted" to true)
                    }
                    val conn = Connection(commandSocket, eventSocket, trace, route.network,
                        InetSocketAddress(address, PTP_PORT))
                    own = conn
                    conn.command.tcpNoDelay = true
                    try {
                        ensureBudget("建立命令通道")
                        conn.command.soTimeout = budgetCap(HANDSHAKE_SO_TIMEOUT_MS.toLong()).toInt()
                        // AP 给 12 秒（Z6II 实测同值）：机身切 PTP 服务、
                        // 回收上一会话槽时 accept 会晚几秒，4.5 秒会被误判成「没接受连接」。
                        val connectTimeoutMs =
                            if (mode == ConnectionMode.CAMERA_AP) AP_SOCKET_CONNECT_TIMEOUT_MS.toLong()
                            else SOCKET_CONNECT_TIMEOUT_MS.toLong()
                        conn.command.connect(
                            InetSocketAddress(address, PTP_PORT),
                            budgetCap(connectTimeoutMs).toInt()
                        )
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        runCatching { conn.close() }
                        throw e
                    } catch (e: Exception) {
                        lastTcpError = e
                        // 客户端自己先关：别让半开连接在机身槽里再挂 4.5 秒
                        runCatching { conn.close() }
                        val localIp = if (mode == ConnectionMode.CAMERA_AP) {
                            runCatching { CameraLanProbe.localIpForSubnet(targetIp) }.getOrNull()
                        } else null
                        DoukLog.w("NikonPtp", "TCP_RETRY_FAIL", "target" to "$targetIp:$PTP_PORT",
                            "attempt" to tcpAttempt, "max" to tcpAttempts,
                            "type" to e::class.java.simpleName, "error" to (e.message ?: ""),
                            "onCameraNet" to (localIp ?: "-"))
                        if (tcpAttempt >= tcpAttempts) throw e
                        continue
                    }
                    connected = conn
                    synchronized(lifecycle) {
                        if (generation != token) { conn.close(); throw CancellationException() }
                        connection = conn
                        _connectionStage.value = "正在连接 $targetIp:$PTP_PORT"
                    }
                    listener?.onLog("连接方式 $mode，目标 $targetIp；${if (route.bound) "使用 Wi-Fi 路由" else "使用系统本地路由"}")
                    trace?.note("${conn.label} ROUTE ${route.describe()} mode=$mode target=$address:$PTP_PORT attempt=$tcpAttempt")
                    trace?.note("${conn.label} TCP_COMMAND_CONNECTED local=${conn.command.localSocketAddress} remote=${conn.command.remoteSocketAddress}")
                    DoukLog.d("NikonPtp", "TCP_CONNECTED", "local" to conn.command.localSocketAddress,
                        "remote" to conn.command.remoteSocketAddress, "attempt" to tcpAttempt)
                    break
                }
                val c = connected ?: throw (lastTcpError ?: IOException("相机命令通道连接失败"))
                // 建链后先停 350ms（实测必需）：让机身把这条连接交给 PTP/IP 服务，
                // 立刻灌 Init 会被当成半开连接丢掉，机身屏幕直接弹「连接失败」。
                if (mode == ConnectionMode.CAMERA_AP) {
                    DoukLog.i("NikonPtp", "AP_SETTLE", "ms" to SETTLE_AFTER_TCP_MS)
                    delay(SETTLE_AFTER_TCP_MS)
                }
                // 端口都通了，网络这一层已经没问题：把预算切到「等用户确认」的长窗口。
                budgetMs = PAIRING_BUDGET_MS
                budgetStartedAt = SystemClock.elapsedRealtime()
                _connectionStage.value = "已连上相机端口，等机身确认（请看相机屏幕）"
                DoukLog.i("NikonPtp", "BUDGET_SWITCH", "stage" to "pairing", "budgetMs" to PAIRING_BUDGET_MS)
                val name = (plannedSession.initiatorName + "\u0000").toByteArray(Charsets.UTF_16LE)
                val init = ByteBuffer.allocate(16 + name.size + 4).order(ByteOrder.LITTLE_ENDIAN)
                    .putLong(hostGuid.mostSignificantBits).putLong(hostGuid.leastSignificantBits)
                    .put(name).putInt(0x10000).array()
                c.send(c.command, "command", PtpIpWire.packet(1, init))
                // 最容易误判的一步：二代机收到 Init 后不会立刻回 ACK，而是在机身屏幕上
                // 弹出「连接/配对确认」等人点。旧实现只等 4 秒，等于永远等不到。
                c.command.soTimeout = budgetCap(HANDSHAKE_CONFIRM_MS).toInt()
                val ack = try {
                    PtpIpWire.read(c.command.inputStream, trace = c.record("command"))
                } catch (e: SocketTimeoutException) {
                    DoukLog.e("NikonPtp", "PAIRING_WAIT_TIMEOUT", "target" to "$targetIp:$PTP_PORT",
                        "waitMs" to HANDSHAKE_CONFIRM_MS, "hint" to "camera screen confirmation")
                    throw IOException(
                        "相机端口通了，但机身一直没有回握手确认。请看一眼相机屏幕：应该出现「连接确认 / 配对」提示，" +
                        "在相机上点 OK 或允许即可。如果屏幕没有任何提示，请在相机 Network 菜单确认：" +
                        "Connect to smart device › Wi-Fi connection，出现 Connection type 选项时选 Camera control（不要 Picture transfer），再回来重试。"
                    )
                }
                if (PtpIpWire.type(ack) == 5) {
                    val reason = if (ack.size >= 12) PtpIpWire.le(ack).getInt(8) else -1
                    // 相机端屏幕上那句「连接失败」就对应这里。reason 必须分开说：
                    // 1=不认这个身份（重装/清数据），2=机身正忙（别的设备占着槽），
                    // 3=不接受握手参数（多半是相机向导选错了连接类型），其它按机身主动断开处理。
                    val hint = when (reason) {
                        1 -> "相机不认这个配对身份"
                        2 -> "机身正忙，会话槽被别的设备占着"
                        3 -> "相机不接受本次握手的参数（向导里的连接类型可能选错）"
                        0, -1 -> "相机主动断开，未给出原因"
                        else -> "相机主动断开（reason=$reason）"
                    }
                    DoukLog.e("NikonPtp", "HANDSHAKE_FAIL", "initFail" to reason, "target" to "$targetIp:$PTP_PORT",
                        "hint" to hint)
                    throw IOException(when (reason) {
                        1 -> "相机拒绝此应用的配对身份 (InitFail 1)。若曾重装或清除应用数据，请从旧日志恢复身份，或在相机上新建配置并重新配对。"
                        2 -> "相机正忙，腾不出会话 (InitFail 2)。机身一次只服务一台设备：请在相机「已配对设备」里删掉其它手机 / 电脑端的记录，并确认相机没停在别的传输向导里，再重连。"
                        3 -> "相机不接受本次握手参数 (InitFail 3)。请在相机上把 Connect to smart device › Wi‑Fi connection 的连接类型选成 Camera control（不要 Picture transfer），再回来重试。"
                        else -> "相机拒绝握手 (InitFail $reason)。相机一次只允许一台设备连接：请在相机「已配对设备」里删掉除本机以外的记录（包括其它手机和旧应用），再重连。"
                    })
                }
                if (PtpIpWire.type(ack) != 2 || ack.size < 28) throw IOException("相机握手回复无效")
                val id = PtpIpWire.le(ack).getInt(8)
                c.sessionId = id
                cameraIdentity = ack.copyOfRange(12, 28).joinToString("") { "%02x".format(it) }
                DoukLog.i("NikonPtp", "HANDSHAKE_ACK", "identity" to cameraIdentity.take(12), "sessionId" to id)
                c.events.tcpNoDelay = true
                c.events.soTimeout = budgetCap(HANDSHAKE_SO_TIMEOUT_MS.toLong()).toInt()
                // 事件通道按「可降级」处理（实测部分固件只认命令通道）：
                // 少数机身/固件会接受命令通道、却拒绝或不应答第二个 15740 连接。
                // 图库枚举、下载、属性读写全走命令通道，事件 通道只负责
                // 「新拍了一张」的通知；为它把整条会话判死，用户看到的就是「连不上」。
                var eventsReady = false
                try {
                    c.events.connect(InetSocketAddress(address, PTP_PORT), budgetCap(EVENT_CONNECT_TIMEOUT_MS.toLong()).toInt())
                    trace?.note("${c.label} TCP_EVENT_CONNECTED local=${c.events.localSocketAddress} remote=${c.events.remoteSocketAddress}")
                    // 事件通道同样要等 350ms 再发 Init_Event_Request，否则机身会把事件连接当成
                    // 又一次失败的建链，命令通道随后被一起踢掉。
                    if (mode == ConnectionMode.CAMERA_AP) {
                        DoukLog.i("NikonPtp", "AP_EVENT_SETTLE", "ms" to SETTLE_AFTER_TCP_MS)
                        delay(SETTLE_AFTER_TCP_MS)
                    }
                    c.send(c.events, "event", PtpIpWire.packet(3, ByteBuffer.allocate(4)
                        .order(ByteOrder.LITTLE_ENDIAN).putInt(id).array()))
                    if (PtpIpWire.type(PtpIpWire.read(c.events.inputStream, trace = c.record("event"))) != 4)
                        throw IOException("事件通道握手失败")
                    c.events.soTimeout = 0 // An idle event channel is normal; close() interrupts it.
                    eventsReady = true
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    DoukLog.w("NikonPtp", "EVENT_CHANNEL_UNAVAILABLE", "target" to "$targetIp:$PTP_PORT",
                        "type" to e::class.java.simpleName, "error" to (e.message ?: ""))
                    runCatching { c.events.close() }
                    listener?.onLog("事件通道没建立（机身拒绝第二个连接），先按无事件模式继续连接")
                }
                c.eventsAvailable = eventsReady
                ensureBudget("打开会话")
                val opened = operation(0x1002, intArrayOf(1), expected = c, handshake = true)
                DoukLog.i("NikonPtp", "OPEN_SESSION", "code" to "0x%04X".format(opened.response.code))
                // 0x201E = Session Already Open：机身还留着上一次（可能是被杀进程）的 1 号会话。
                // 实测做法是不把它当失败，直接沿用 1 号会话继续读 DeviceInfo；
                // 否则用户只能去拔相机 Wi-Fi 才能重连。
                if (opened.response.code != 0x2001) {
                    if (opened.response.code == 0x201E) {
                        DoukLog.w("NikonPtp", "SESSION_ALREADY_OPEN", "sessionId" to 1, "target" to targetIp)
                    } else {
                        throw CameraResponse(opened.response.code)
                    }
                }
                val info = operation(0x1001, expected = c, handshake = true)
                DoukLog.i("NikonPtp", "DEVICE_INFO", "code" to "0x%04X".format(info.response.code))
                if (info.response.code != 0x2001) {
                    // 会话没真正成立：OpenSession 过了但机身信息拿不到，不能算「已连接」
                    throw IOException("相机未返回机身信息（0x1001 响应 0x${"%04X".format(info.response.code)}），会话未成立")
                }
                var device = PtpIpWire.deviceInfo(info.data)
                if (device.model.isBlank()) throw IOException("相机返回的机身信息为空，会话未成立")
                // 到这里会话才算真正可用；之前 connection 已发布，外部命令必须挡在 opened 之外。
                c.opened = true
                c.restrictedKind = PtpIpWire.restrictedKind(device.operations)
                c.restricted = c.restrictedKind != PtpIpWire.RestrictedKind.NONE
                c.hostRegistration = 0x952b in device.operations
                c.pollEvents = 0x90c7 in device.operations
                c.operations = device.operations.toSet()
                trace?.note("${c.label} CAPABILITIES restricted=${c.restricted} kind=${c.restrictedKind} operations=${device.operations.joinToString { "0x" + it.toString(16) }} properties=${device.properties.joinToString { "0x" + it.toString(16) }}")
                _cameraLabel.value = "${device.model} · ${device.firmware}"
                // 按机身自报型号选协议档案；没登记的型号落到通用档案，不猜。
                val profile = NikonProtocols.of(device.model)
                _protocol.value = profile
                c.protocol = profile
                DoukLog.i("NikonPtp", "PROTOCOL_SELECT", "id" to profile.id, "label" to profile.label,
                    "model" to device.model, "firmware" to device.firmware,
                    "transfer" to profile.transfer.name, "liveView" to profile.liveViewFrame.name,
                    "fastHandles" to profile.fastStorageHandles, "note" to profile.note)
                sensorSizeForModel(device.model).let { (w, h) ->
                    sensorWidthPx = w
                    sensorHeightPx = h
                    DoukLog.i("NikonPtp", "SENSOR_SIZE", "model" to device.model, "size" to "${w}x$h")
                }
                DoukLog.i("NikonPtp", "CAPABILITIES", "model" to device.model, "firmware" to device.firmware,
                    "commands" to device.operations.size, "props" to device.properties.size, "restricted" to c.restricted)
                // 把机身公布的操作码整份落盘：排查图库/取景为什么被拒时按这个对表
                DoukLog.i("NikonPtp", "OPERATIONS",
                    "ops" to device.operations.joinToString(",") { "0x" + it.toString(16) })
                listener?.onLog("相机 ${device.model}，固件 ${device.firmware}，上报 ${device.operations.size} 个命令和 ${device.properties.size} 个属性")

                // 尼康 Z 系列机型连上后必须先发 ChangeApplicationMode(0x9435, p1=1)
                // 才会把相机从受限保护态切到"应用控制"模式。但旧 Z 在本地 Wi‑Fi/手机热点
                // 下本来就是相机的 Computer 会话，官方也把它当只读受限会话，不能盲目去「解锁」；
                // 否则会把正常的电脑会话误判成待配对，甚至把机身控制权抢过来导致不稳定。
                val expectedComputer = plannedSession.expectedRestricted
                var unlockCode = -1
                if (c.restricted && !expectedComputer) {
                    val unlock = runCatching { operation(0x9435, intArrayOf(1), expected = c) }.getOrNull()
                    unlockCode = unlock?.response?.code ?: -1
                    DoukLog.i("NikonPtp", "APP_MODE", "op" to "0x9435", "code" to "0x%04X".format(unlockCode))
                    trace?.note("${c.label} APP_MODE code=0x${"%04X".format(unlockCode)}")
                    if (unlockCode == 0x2001) {
                        val info2 = runCatching { operation(0x1001, expected = c) }.getOrNull()
                        if (info2 != null && info2.response.code == 0x2001) {
                            val d2 = PtpIpWire.deviceInfo(info2.data)
                            val kind2 = PtpIpWire.restrictedKind(d2.operations)
                            DoukLog.i("NikonPtp", "CAPABILITIES_AFTER_MODE",
                                "commands" to d2.operations.size, "props" to d2.properties.size,
                                "restricted" to (kind2 != PtpIpWire.RestrictedKind.NONE),
                                "kind" to kind2)
                            trace?.note("${c.label} CAPABILITIES_AFTER_MODE ops=${d2.operations.joinToString { "0x" + it.toString(16) }}")
                            if (d2.operations.size >= device.operations.size) {
                                device = d2
                                c.restrictedKind = kind2
                                c.restricted = kind2 != PtpIpWire.RestrictedKind.NONE
                                c.hostRegistration = 0x952b in d2.operations
                                c.pollEvents = 0x90c7 in d2.operations
                                c.operations = d2.operations.toSet()
                            }
                        }
                    }
                }
                if (c.restricted) {
                    val busyCodes = setOf(0x2019, 0xA004, 0x200F, 0x2016)
                    // 切换到应用控制模式被拒，且相机回的是「忙」类错误码：说明机身正在
                    // 「连接至计算机」模式，控制权已经在电脑端（Camera Control Pro / NX Tether）。
                    // 这不是待配对，让用户去点配对只会白折腾。
                    // 电脑会话已经能读图，不要因为 0x9435 回「忙」就退化成完全不可用；
                    // 先把 Computer 会话接住，只有认不出媒体读取能力的受限态才归到「电脑占用」。
                    if (unlockCode in busyCodes && c.restrictedKind != PtpIpWire.RestrictedKind.COMPUTER) {
                        _hostBusy.value = true
                        DoukLog.w("NikonPtp", "HOST_BUSY", "model" to device.model,
                            "unlockCode" to "0x%04X".format(unlockCode),
                            "commands" to device.operations.size)
                        withContext(Dispatchers.Main) {
                            synchronized(lifecycle) {
                                if (generation != token) throw CancellationException()
                                _connectionStage.value = "相机被计算机占用：控制不可用"
                            }
                        }
                        listener?.onLog("相机在「连接至计算机」模式，控制权在电脑端，机身会拒绝连镜的操作。要控制相机请在相机上改成「连接至智能设备」。")
                        // 这种会话不取景、不列图库，但仍要喂白名单保活，
                        // 否则相机在等电脑时会把 Wi‑Fi 睡过去，用户看到的就是「时不时断开」。
                        launch { keepAliveLoop(c) }
                        return@launch
                    }

                    // 电脑会话不是待配对：相机公布了一批媒体读取命令，能浏览/下载，只是
                    // 删除、写入、拍摄、GPS 被拒。以前这种会话会被当成「待配对」弹验证码，
                    // 或者被 operation() 的白名单一刀切连图库都读不了，这里分开处理。
                    if (c.restrictedKind == PtpIpWire.RestrictedKind.COMPUTER) {
                        _restrictedSession.value = true
                        _pairingRequired.value = false
                        val actualReason = if (expectedComputer) {
                            "机型/拓扑判定为旧 Z + 本地 Wi‑Fi/手机热点：相机只提供 Computer 受限会话"
                        } else {
                            "相机实际返回 Computer 受限命令集：保留图库读取，关闭控制与 GPS；要完整控制请改用相机热点"
                        }
                        _sessionPlan.value = plannedSession.copy(
                            role = NikonSessionRole.COMPUTER,
                            reason = actualReason
                        )
                        DoukLog.i("NikonPtp", "COMPUTER_SESSION", "model" to device.model,
                            "commands" to device.operations.size, "expected" to plannedSession.role.name,
                            "readOnly" to true)
                        listener?.onLog("相机进入电脑受限会话（$actualReason）。可以浏览/下载图库，不能删除/写入机内文件，也不能推 GPS。")
                        acquireWifiLock()
                        withContext(Dispatchers.Main) {
                            synchronized(lifecycle) {
                                if (generation != token) throw CancellationException()
                                _isConnected.value = true
                                _connectionStage.value = "已连接 ${device.model}（电脑受限会话：可读图，控制/GPS 不可用）"
                                listener?.onConnected()
                            }
                        }
                        launch { keepAliveLoop(c) }
                        if (c.eventsAvailable) launch { listenEvents(c, token) }
                        launch { receiveNewPhotos(c, listener) }
                        return@launch
                    }

                    // 相机只给 0x952b(请求配对) / 0x935a(提交确认) 这一小组命令时，说明它在等配对，
                    // 不是连接失败。这里绝不能抛异常关会话，否则永远没机会把配对做下去。
                    _pairingRequired.value = true
                    DoukLog.i("NikonPtp", "PAIRING_REQUIRED", "model" to device.model,
                        "commands" to device.operations.size, "props" to device.properties.size, "unlockCode" to "0x%04X".format(unlockCode))
                    withContext(Dispatchers.Main) {
                        synchronized(lifecycle) {
                            if (generation != token) throw CancellationException()
                            _connectionStage.value = "相机待配对：请点「确认匹配」，机身会重启 Wi‑Fi 并自动重连"
                        }
                    }
                    listener?.onLog("相机处于待配对状态（仅 ${device.operations.size} 个命令）。点「确认匹配」即可继续。")
                    // 配对窗口里也要保活，否则等用户去点机身验证码时连接先断了。
                    launch { keepAliveLoop(c) }
                    // 不再自动发 0x952B：自动流程会在用户点「确认匹配」的同时再发一遍注册，
                    // 两条 0x935A 撞在一起，机身会回绝后到的那条；用户看到的就是
                    // 「相机显示配对成功、App 报配对失败」。这里只把会话挂住，等用户触发。
                    return@launch
                }
                _restrictedSession.value = false
                _pairingRequired.value = false
                // 旧 Z 的 STA 预期是 Computer，但某些固件/菜单组合实际给了完整控制；
                // 以相机真实能力为准，把会话角色回写成 SmartDevice。
                if (plannedSession.expectedRestricted) {
                    _sessionPlan.value = plannedSession.copy(
                        role = NikonSessionRole.SMART_DEVICE,
                        reason = plannedSession.reason + "；机身实际返回完整控制，按 SmartDevice 会话处理"
                    )
                } else {
                    _sessionPlan.value = plannedSession
                }
                acquireWifiLock()
                withContext(Dispatchers.Main) {
                    synchronized(lifecycle) {
                        if (generation != token) throw CancellationException()
                        _isConnected.value = true
                        _connectionStage.value = "已连接 ${device.model}，准备取景"
                        listener?.onConnected()
                    }
                }
                if (c.eventsAvailable) launch { listenEvents(c, token) }
                launch { receiveNewPhotos(c, listener) }
                launch { pollPhotoEvents(c) }
                launch { keepAliveLoop(c) }
                // 取景只在用户打开全屏监视时才启动：常开会让相机一直处于「取景事务」中，
                // 读机身图库、写曝光参数都会被回 0x2019 / 0xA002，白耗电还抢不到属性。
            } catch (e: CancellationException) { own?.close(); throw e
            } catch (e: Exception) {
                trace?.note("CONNECT_ERROR session=${own?.label} stage=${_connectionStage.value} local=${own?.command?.localSocketAddress}\n${e.stackTraceToString()}")
                own?.close()
                withContext(Dispatchers.Main) {
                    synchronized(lifecycle) {
                        if (generation == token) {
                            val onCameraNet = context?.let { CameraLanProbe.localIpForSubnet(cameraIp) }
                            val usedLocal = own?.command?.localSocketAddress?.let {
                                (it as? java.net.InetSocketAddress)?.address?.hostAddress
                            }
                            // 包从别的网卡发出去了（例如 VPN 的 172.17.x.x），相机根本收不到
                            val wentOffSubnet = usedLocal != null && onCameraNet == null
                            val vpn = vpnActive(context)
                            // 失败原因按「能不能到相机网段 → 端口通不通 → 握手有没有应答」三层归类，
                            // 每层都给下一步动作。界面直接显示这一句，用户不用翻日志就知道该做什么。
                            val friendly = when {
                                // 本机热点还在跑：相机热点会被系统收回，先说这个，免得用户以为网段填错
                                onCameraNet == null && SoftApDetector.describe(context) != null ->
                                    "本机「个人热点」还开着（${SoftApDetector.describe(context)}），它和相机热点抢同一张 Wi‑Fi 网卡，" +
                                        "加入的相机热点会被系统收回。请先在 设置 › 连接与共享 › 个人热点 关闭热点，再点重试"
                                onCameraNet == null && e is java.net.ConnectException ->
                                    "手机不在相机网段（本机 ${CameraLanProbe.localNetworkSummary()}，相机 $cameraIp）。先在系统 WLAN 里连上相机显示的热点，出现「无法访问互联网」提示时选择保持连接，再点重试"
                                onCameraNet == null && e is java.net.SocketTimeoutException ->
                                    "手机不在相机网段（本机 ${CameraLanProbe.localNetworkSummary()}，相机 $cameraIp），连接包发不到机身。请确认 WLAN 连的是相机热点（不是家里的路由器），关闭 VPN / 双网加速后重试"
                                wentOffSubnet && vpn ->
                                    "流量被 VPN 接管了（本机出口 $usedLocal），相机的连接包发不到。请在系统设置里关闭 VPN / 代理，或把「连镜」加入该 VPN 的分应用直连名单后重试"
                                wentOffSubnet ->
                                    "流量走了非 Wi-Fi 网卡（本机出口 $usedLocal），相机收不到。请关闭 VPN / Wi-Fi 双网加速 / 移动数据后重试"
                                e is java.net.ConnectException ->
                                    "相机 Wi-Fi 已连上（本机 $onCameraNet），但 $cameraIp:$PTP_PORT 没有开放。相机可能已休眠或退出了「连接至智能设备」：在相机上重新进入 Wi-Fi 连接画面，再点重试"
                                e is java.net.SocketTimeoutException ->
                                    "相机 Wi-Fi 已连上（本机 $onCameraNet），但机身 $cameraIp:$PTP_PORT 连续 $AP_TCP_ATTEMPTS 次都没有接受连接。" +
                                        "常见原因：① 相机已退出「连接至智能设备 / 连接到 PC」画面（机身熄屏后 Wi-Fi 服务会停，热点却还留着），回到该画面选 Camera control 再重试；" +
                                        "② 相机被别的设备占着（另一台手机 / 电脑端控制软件），在相机「已配对设备」里断开其它设备；" +
                                        "③ 相机刚掉过电、Wi-Fi 服务还没起来，等机身 Wi-Fi 图标稳定 10 秒再点重试"
                                else -> e.message ?: "连接失败"
                            }
                            DoukLog.e("NikonPtp", "CONNECT_FAIL", "stage" to _connectionStage.value,
                                "error" to (e.message ?: e::class.java.simpleName), "type" to e::class.java.simpleName,
                                "onCameraNet" to (onCameraNet ?: "-"), "usedLocal" to (usedLocal ?: "-"),
                                "vpn" to vpn,
                                "localNets" to CameraLanProbe.localNetworkSummary())
                            _connectionStage.value = "连接失败：$friendly"
                            _isConnected.value = false
                            connection = null
                            listener?.onDisconnected(friendly)
                        }
                    }
                }
            } finally {
                // 无论成功、失败还是取消，都要把进程默认网络恢复，避免影响更新检查、FTP 等其它网络行为。
                if (processBound) {
                    runCatching { cm?.bindProcessToNetwork(null) }
                    DoukLog.i("NikonPtp", "PROCESS_BIND_RESTORE", "target" to cameraIp)
                }
            }
        }
    }

    /**
     * 建 socket 时显式绑到相机所在网络。
     * HarmonyOS / 部分国产 ROM 上 `network.socketFactory.createSocket()` 只是打了个标记，
     * 一旦手机开着 VPN、代理或「双网加速」，实际发包仍会走 tun 网卡（表现为本机地址变成
     * 172.17.x.x，相机侧收到的是陌生源地址，直接 ECONNABORTED）。这里补一次
     * `Network.bindSocket()`，把 socket 真正钉在 Wi-Fi 上，并把失败原因记进日志。
     */
    private fun openCameraSocket(network: Network?): Socket {
        val socket = network?.socketFactory?.createSocket() ?: Socket()
        if (network != null) {
            runCatching { network.bindSocket(socket) }
                .onFailure { DoukLog.w("NikonPtp", "NET_BIND_FAIL", "error" to (it.message ?: it::class.java.simpleName)) }
        }
        // 长连接：相机进休眠/路由器 NAT 超时后，没有 TCP keepalive 的半开连接会「看着在线、
        // 发出去没回」，用户得手动断开重连。开启探测让系统较早收回死连接，交给重连逻辑处理。
        runCatching { socket.keepAlive = true }
        // 大包接收缓冲：取景 JPEG 与图库原图都是连续大包，系统默认约 64KB 窗口会让
        // 机身发一段就停下来等窗口更新，在 AP 直连（本身吞吐就差）上表现为
        // 「单张图取十几秒」甚至命令超时。
        runCatching { socket.receiveBufferSize = 2 shl 20 }
            .onFailure { DoukLog.w("NikonPtp", "SO_RCVBUF_FAIL", "error" to (it.message ?: "")) }
        return socket
    }

    /** 是否存在接管流量的 VPN / 代理网络。 */
    private fun vpnActive(context: Context?): Boolean {
        val cm = context?.applicationContext
            ?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        return runCatching {
            cm.allNetworks.any { n ->
                cm.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            }
        }.getOrDefault(false)
    }

    fun stopNikonWatch() {
        trace?.note("STOP requested stage=${_connectionStage.value}")
        synchronized(lifecycle) {
            generation++
            _isConnected.value = false
            _isLiveViewActive.value = false
            _pairingRequired.value = false
            _hostBusy.value = false
            _restrictedSession.value = false
            _sessionPlan.value = null
            val closing = connection
            // 先置位再摘连接：在途那条事务会在下一个读分片前抛错退出，把锁让出来，
            // CloseSession 才有机会在机身还认这条会话时发出去。
            closing?.closing = true
            connection = null
            // 断链前先发 CloseSession(0x1003)，让机身当场释放 15740 的会话槽再关 socket。
            // 直接掐 TCP 的话，相机那边还会把这次会话记几秒，紧接着重连就吃 Init_Fail 2。
            // 400ms 短超时 + 2.4s 总上限：机身不答也不能把「断开」按钮卡住。
            closing?.let { c ->
                c.trace?.note("${c.label} CLOSE_SESSION")
                scope.launch {
                    // 这里不能走 operation()：它要求 connection === c，而本函数已经把 connection
                    // 置空、交给更新的会话，直接发原始事务才不会自己把自己挡回去。
                    runCatching {
                        withTimeoutOrNull(2400) {
                            c.mutex.withLock {
                                withContext(Dispatchers.IO) {
                                    c.command.soTimeout = 400
                                    val r = PtpIpWire.transaction(
                                        c.command.inputStream, c.command.outputStream,
                                        c.transaction++, 0x1003, intArrayOf(), null, PtpIpWire.MAX_DATA
                                    )
                                    DoukLog.i("NikonPtp", "CLOSE_SESSION",
                                        "code" to "0x%04X".format(r.response.code))
                                }
                            }
                        }
                    }
                    c.close()
                }
            }
            watchJob?.cancel(); watchJob = null
            liveViewJob?.cancel(); liveViewJob = null
            releaseWifiLock()
            _liveViewBitmap.value = null
            _metrics.value = LiveMetrics()
            _connectionStage.value = "未连接"
            _cameraLabel.value = ""
            _protocol.value = NikonProtocols.GENERIC
            storageCache = null
        }
    }

    /** 系统通知网络没了：直接把当前会话按掉线处理，不等下一次命令超时。 */
    fun notifyNetworkLost(reason: String) {
        val c = synchronized(lifecycle) { connection } ?: return
        c.trace?.note("${c.label} NETWORK_LOST $reason")
        transportFailed(c, reason)
    }

    private fun transportFailed(c: Connection, reason: String) {
        c.trace?.note("${c.label} TRANSPORT_FAILED $reason")
        ioTimeoutStreak = 0
        liveViewRequested = false
        synchronized(lifecycle) {
            c.closing = true
            c.close()
            if (connection !== c) return
            connection = null
            _isConnected.value = false
            _isLiveViewActive.value = false
            _liveViewBitmap.value = null
            _connectionStage.value = "连接中断：$reason"
            _protocol.value = NikonProtocols.GENERIC
            liveViewJob?.cancel()
            releaseWifiLock()
            activeListener?.onDisconnected(reason)
        }
    }

    private suspend fun operation(code: Int, params: IntArray = intArrayOf(), data: ByteArray? = null,
        expected: Connection? = connection,
        onDataProgress: ((Long, Long) -> Unit)? = null,
        timeoutMs: Long? = null,
        /** 非空时 GetObject 的数据直接落流，避免几 GB 视频把内存打爆。 */
        dataSink: java.io.OutputStream? = null,
        /** 仅握手阶段的 OpenSession/GetDeviceInfo 允许在 opened=false 时发送。 */
        handshake: Boolean = false): PtpIpWire.Result {
        val c = expected ?: throw IOException("尚未连接相机")
        return c.mutex.withLock {
            // Once sent, drain the entire transaction even if the caller is cancelled.
            withContext(Dispatchers.IO + NonCancellable) {
                if (c.closing) throw IOException("连接正在断开")
                if (!c.opened && !handshake) throw IOException("相机会话尚未就绪")
                if (connection !== c) throw IOException("连接已更换")
                if (c.restricted && !PtpIpWire.restrictedAllows(c.restrictedKind, code)) {
                    c.trace?.note("${c.label} OP_BLOCKED restricted profile opcode=0x${code.toString(16)} kind=${c.restrictedKind} hostBusy=${_hostBusy.value}")
                    // 三种受限要分开说：电脑会话是只读不是待配对；电脑占用是控制权在电脑端；
                    // 只有真正的最小命令集才让用户去点配对。
                    throw IOException(
                        when {
                            _hostBusy.value -> "相机在「连接至计算机」模式，控制权在电脑端，这项操作被机身拒绝"
                            c.restrictedKind == PtpIpWire.RestrictedKind.COMPUTER ->
                                "相机当前是电脑受限会话：只能读图，不能删除/写入/拍摄或推 GPS。要完整控制请改用相机热点"
                            else -> "相机当前仅公布有限命令；已暂停控制操作，等待配对流程验证"
                        }
                    )
                }
                try {
                    val sampled = code != 0x9203 || c.transaction % 30 == 0
                    val startedAt = System.nanoTime()
                    if (sampled) c.trace?.note("${c.label} OP_BEGIN opcode=0x${code.toString(16)} transaction=${c.transaction} params=${params.joinToString()} outbound=${data?.size ?: 0}")
                    // 握手期的 OpenSession(0x1002) / GetDeviceInfo(0x1001) 单独给 6 秒：
                    // 相机真在应答就是毫秒级，超过 6 秒基本等于「端口通了但机身不应答」，
                    // 早点失败比让用户干等 12 秒更接近官方 App 的反馈速度。
                    val timeout = timeoutMs ?: when (code) {
                        0x9203 -> 4000L
                        0x1009 -> if (dataSink != null) 600_000L else 90_000L
                        0x1002, 0x1001 -> 6_000L
                        in SOFT_TIMEOUT_OPS -> QUERY_OP_TIMEOUT_MS
                        else -> DEFAULT_OP_TIMEOUT_MS
                    }
                    val deadline = System.nanoTime() + timeout * 1_000_000
                    val result = PtpIpWire.transaction(c.command.inputStream, c.command.outputStream,
                        c.transaction++, code, params, data,
                        if (code == 0x9203) 16 * 1024 * 1024
                        else if (dataSink != null) Int.MAX_VALUE else PtpIpWire.MAX_DATA,
                        trace = { direction, bytes ->
                            if (sampled || direction.startsWith("RX_PARTIAL") || direction == "RX_INVALID_HEADER")
                                c.record("command")(direction, bytes)
                        }, onDataProgress = { copied, total -> onDataProgress?.invoke(copied, total) },
                        dataSink = dataSink,
                        beforeRead = {
                            // 会话正在拆：立刻停读并抛错，把锁让给 CloseSession，
                            // 否则机身要等满一条超时才收到关闭请求，下一轮重连必吃 Init_Fail。
                            if (c.closing) throw IOException("连接正在断开")
                            c.command.soTimeout = PtpIpWire.remainingMillis(deadline)
                        }
                    )
                    val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000
                    if (code == 0x9203 && (elapsedMs >= 250 || result.response.code != 0x2001))
                        c.trace?.note("${c.label} FRAME_RESULT transaction=${result.response.transaction} code=0x${result.response.code.toString(16)} bytes=${result.data.size} elapsedMs=$elapsedMs")
                    // 成功一次就清掉超时计数，避免相机偶尔忙一下被当成掉线。
                    ioTimeoutStreak = 0
                    result
                } catch (e: IOException) {
                    c.trace?.note("${c.label} OP_ERROR opcode=0x${code.toString(16)}\n${e.stackTraceToString()}")
                    // 单次读超时（相机正在写卡/取景）不立刻拆会话；连续超时才按真实掉线处理。
                    // 受限会话（待配对 / 电脑占用）机身响应更慢，门限放宽到 5 次，
                    // 否则电脑端一抢总线就会表现为「时不时断开」。
                    val timedOut = e is SocketTimeoutException ||
                        (e.message?.contains("timed out", true) == true) ||
                        (e.message?.contains("超时") == true)
                    // 查询类命令（枚举存储 / 读属性 / 取缩略图）超时只是「这一条慢」，
                    // 绝不能因此判掉线：机身正在遍历存储卡时，后面排队的控制命令也会跟着
                    // 一起超时，旧逻辑就这样把整场会话拆掉，用户看到的是「刚连上就断开、
                    // 图库和控制全不能用」。
                    if (timedOut && code in SOFT_TIMEOUT_OPS) {
                        c.trace?.note("${c.label} OP_TIMEOUT_QUERY opcode=0x${code.toString(16)}")
                        // 【命令流错位防御】超时放弃事务后，机身迟到的响应字节会留在 socket 里，
                        // 被下一条命令当自己的响应读走，之后所有命令读到错位数据快速失败
                        // （12:19 会话：0x9010 超时 → 图库读不出 + 二次进监视黑屏）。
                        // 排干残留：短窗口内把缓冲区里能读的都读掉；排不干净说明相机还在
                        // 发这条事务的数据，命令流已不可信，强制重连。
                        drainOrReconnect(c, code)
                        throw IOException("相机响应超时（会话保留，可重试）：${e.message}")
                    }
                    // 会话已建立时，超时只当「相机这一刻没回」，不当掉线：
                    // 机身遍历存储卡 / 写卡时所有命令都会排队变慢，只有真正 EOF / RST
                    // 才说明链路断了。连续 10 次真的一点不回（约几分钟）才按掉线处理。
                    val streakLimit = if (_isConnected.value) 10 else 5
                    if (timedOut && ++ioTimeoutStreak < streakLimit) {
                        c.trace?.note("${c.label} OP_TIMEOUT_SOFT streak=$ioTimeoutStreak opcode=0x${code.toString(16)}")
                        throw IOException("相机响应超时（会话保留，可重试）：${e.message}")
                    }
                    transportFailed(c, e.message ?: "网络异常")
                    throw e
                }
            }
        }
    }

    private suspend fun sendOperation(
        opCode: Short,
        params: IntArray = intArrayOf(),
        onDataProgress: ((Long, Long) -> Unit)? = null,
        timeoutMs: Long? = null
    ): ByteArray? {
        val result = operation(opCode.toInt() and 0xffff, params, onDataProgress = onDataProgress, timeoutMs = timeoutMs)
        if (result.response.code != 0x2001) throw CameraResponse(result.response.code)
        return result.data
    }

    /**
     * 【命令流错位防御】事务超时放弃后，机身迟到的响应字节还留在命令 socket 里。
     * 下一条命令会把这些字节当成自己的响应头读走，从此命令流错位——之后所有命令
     * 快速失败（图库读不出、二次进监视黑屏），且不会自愈。
     *
     * 处理：给机身一个短窗口（800ms）把这条事务的尾巴吐完，能排干就继续用会话；
     * 排不干净（相机还在持续发数据）说明流已不可信，走 transportFailed 强制重连。
     */
    private fun drainOrReconnect(c: Connection, code: Int) {
        try {
            val deadline = System.currentTimeMillis() + 800
            // 必须按 PTP/IP 包头整包排干；直接 read(buf) 可能在包中途超时，
            // 留下半个包给下一条命令，读出 0x7BCFA931 这类假包长后整条会话报废。
            val drained = PtpIpWire.drain(
                c.command.inputStream,
                beforeRead = {
                    val left = (deadline - System.currentTimeMillis()).coerceAtLeast(1L)
                    c.command.soTimeout = minOf(200L, left).toInt()
                },
                keepGoing = { System.currentTimeMillis() < deadline },
                trace = { direction, bytes -> c.record("command")(direction, bytes) }
            )
            DoukLog.i("NikonPtp", "DRAIN_OK", "opcode" to "0x%04X".format(code), "bytes" to drained)
        } catch (e: Exception) {
            // 排干过程本身出错：流状态未知，按掉线处理
            DoukLog.w("NikonPtp", "DRAIN_FAIL", "opcode" to "0x%04X".format(code),
                "error" to (e.message ?: e::class.java.simpleName))
            transportFailed(c, "命令流状态未知（${e.message}），需要重连")
        }
    }

    /** 解析 PTP 的 UINT32 数组（第一项是元素个数） */
    private fun parseU32Array(packet: ByteArray?): List<Int> {
        if (packet == null || packet.size < 8) return emptyList()
        val buffer = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN)
        val count = buffer.getInt(0)
        if (count <= 0 || count > 100000) return emptyList()
        val out = ArrayList<Int>(count)
        for (i in 0 until count) {
            if (4 + i * 4 + 4 > packet.size) break
            out.add(buffer.getInt(4 + i * 4))
        }
        return out
    }

    /**
     * ImagingConsole 的现代元数据图库要求三条同时成立：
     * 0x9434 GetObjectsMetaData、0x9421/0x9431 现代能力都已公布，且当前不是
     * Computer 受限会话（旧 Z 的电脑会话只走标准句柄）。
     */
    private fun supportsModernMetadata(c: Connection): Boolean {
        val ops = c.operations
        return ops.isNotEmpty() &&
            0x9434 in ops && 0x9421 in ops && 0x9431 in ops &&
            c.restrictedKind != PtpIpWire.RestrictedKind.COMPUTER
    }

    /**
     * 事件通道监听。只有「本条连接仍然是当前会话」时才允许上报断线：
     * 主动 stopNikonWatch / 换新会话都会先自增 generation 再 close 旧 socket，
     * 旧线程读到 EOF 时 generation 已变，不能再把这次主动关闭当成相机掉线。
     */
    private suspend fun listenEvents(c: Connection, token: Long) {
        while (connection === c) {
            val socket = c.events
            try {
                while (connection === c && !socket.isClosed) {
                    val packet = PtpIpWire.read(socket.inputStream, trace = c.record("event"))
                    when (PtpIpWire.type(packet)) {
                        8 -> {
                            val event = PtpIpWire.response(packet, 8)
                            event.parameters.firstOrNull()?.let { photoEvent(c, event.code, it) }
                        }
                        13 -> { c.send(socket, "event", PtpIpWire.packet(14)); socket.outputStream.flush() }
                    }
                }
                // socket 被主动关闭且没有被替换（退出会话）：直接结束，避免空转。
                if (c.events === socket && socket.isClosed) return
                continue
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // 事件通道被我们自己换掉时，旧 socket 会抛 "Socket closed"，这不是故障。
                if (c.events !== socket) continue
                c.trace?.note("${c.label} EVENT_ERROR\n${e.stackTraceToString()}")
                val stillCurrent = synchronized(lifecycle) {
                    connection === c && generation == token
                }
                if (!stillCurrent) {
                    c.trace?.note("${c.label} EVENT_CLOSED_SUPERSEDED token=$token generation=$generation")
                    return
                }
                // 只有事件通道断了、命令通道还活着：不判整条连接死亡，避免界面反复横跳。
                // 真掉线时下一条命令会自己失败并走 transportFailed。
                val commandAlive = runCatching { probeCommandAlive(c) }.getOrDefault(false)
                if (!commandAlive) {
                    transportFailed(c, "事件通道中断：${e.message}")
                    return
                }
                // 关键：PTP/IP 允许用同一个 session id 重新 Init_Event_Request。
                // 以前这里只降级成 0x90C7 轮询，每 2 秒唤醒一次机身和 Wi‑Fi，回传也变慢。
                if (reopenEventChannel(c)) {
                    activeListener?.onLog("事件通道已断开，已按原会话重建，照片回传恢复即时通知")
                    continue
                }
                c.trace?.note("${c.label} EVENT_CHANNEL_LOST command=alive reason=${e.message}")
                DoukLog.w("NikonPtp", "EVENT_CHANNEL_LOST", "reason" to (e.message ?: ""))
                activeListener?.onLog("事件通道已断开，控制通道仍在线；拍摄回传改由轮询兜底")
                return
            }
        }
    }

    /**
     * 命令通道还活着、只有事件通道断了时，用同一个会话号重开事件通道。
     * 三次退避（立即 / 1s / 2s），成功后把旧 socket 换掉，读循环下一轮自动接上新 socket。
     */
    private suspend fun reopenEventChannel(c: Connection): Boolean = withContext(Dispatchers.IO) {
        val remote = c.remote ?: return@withContext false
        for (attempt in 0 until 3) {
            if (attempt > 0) delay(1_000L * (1 shl (attempt - 1)))
            if (connection !== c) return@withContext false
            val fresh = runCatching {
                val s = openCameraSocket(c.network)
                s.tcpNoDelay = true
                s.soTimeout = HANDSHAKE_SO_TIMEOUT_MS
                s.connect(remote, EVENT_CONNECT_TIMEOUT_MS)
                c.send(s, "event", PtpIpWire.packet(3, ByteBuffer.allocate(4)
                    .order(ByteOrder.LITTLE_ENDIAN).putInt(c.sessionId).array()))
                if (PtpIpWire.type(PtpIpWire.read(s.inputStream, trace = c.record("event"))) != 4)
                    throw IOException("事件通道重建被拒绝")
                // 空闲事件通道不该超时；close() 会打断阻塞读。
                s.soTimeout = 0
                s
            }.onFailure {
                c.trace?.note("${c.label} EVENT_REOPEN_FAIL attempt=${attempt + 1} reason=${it.message}")
            }.getOrNull()
            if (fresh != null) {
                val old = c.events
                c.events = fresh
                runCatching { old.close() }
                c.trace?.note("${c.label} EVENT_REOPEN_OK attempt=${attempt + 1} session=${c.sessionId}")
                DoukLog.i("NikonPtp", "EVENT_REOPEN", "attempt" to (attempt + 1), "sessionId" to c.sessionId)
                return@withContext true
            }
        }
        false
    }

    /** 事件通道断掉后，用一次最轻的 GetDeviceInfo 判断命令通道是否还活着。 */
    private suspend fun probeCommandAlive(c: Connection): Boolean = c.mutex.withLock {
        try {
            c.command.soTimeout = 2500
            val result = PtpIpWire.transaction(c.command.inputStream, c.command.outputStream,
                c.transaction++, 0x1001, intArrayOf(), null, PtpIpWire.MAX_DATA, trace = { _, _ -> })
            result.response.code == 0x2001
        } finally {
            // 和 operation() 的默认预算保持一致，别让两套超时值互相打架。
            c.command.soTimeout = DEFAULT_OP_TIMEOUT_MS.toInt()
        }
    }

    private fun photoEvent(c: Connection, code: Int, handle: Int) {
        if (code != 0x4002 && code != 0xc101) return
        c.trace?.note("${c.label} PHOTO_EVENT code=0x${code.toString(16)} handle=$handle enabled=$autoTransferJpeg")
        if (connection !== c || handle == 0) return
        // 先通知图库：这两个事件给出的句柄不在 GetObjectHandles 里，
        // 关掉自动回传时界面也照样要能看到刚拍的那张。
        activeListener?.onNewPhotoHandle(handle)
        if (!autoTransferJpeg || !c.pendingPhotos.add(handle)) return
        if (c.photos.trySend(handle).isFailure) {
            c.pendingPhotos.remove(handle)
            activeListener?.onTransferStatus("回传队列已满，请暂缓拍摄")
        }
    }

    private suspend fun pollPhotoEvents(c: Connection) {
        while (connection === c) {
            val enabled = autoTransferJpeg
            // 关掉自动回传后没必要每 2 秒发一次 0x90C7：相机 Wi‑Fi 和机身都会被无谓唤醒。
            // 取景时降到 3 秒（画面本身在保活），纯待机且不回传时 8 秒一次即可，
            // 重新打开自动回传最多 8 秒内接上，不会漏掉刚拍的照片。
            delay(
                when {
                    !enabled -> 8_000L
                    _isLiveViewActive.value -> 3_000L
                    else -> 2_000L
                }
            )
            // 读机身图库时先别抢命令通道：尼康在枚举对象期间收到 0x90C7 会直接取消事务（0x201F）
            if (storageBusy) continue
            if (c.pollEvents && !c.restricted) {
                try {
                    val result = operation(0x90c7, expected = c)
                    if (result.response.code == 0x2001) {
                        val events = NikonPhotoEvents.parse(result.data)
                        // Drain while disabled as well, so stale events do not accumulate.
                        if (enabled) events.forEach { photoEvent(c, it.first, it.second) }
                    } else if (result.response.code != 0x2019) {
                        c.pollEvents = false
                        activeListener?.onLog("新照片轮询不受支持：0x${result.response.code.toString(16)}，保留事件通道监听")
                    }
                } catch (e: CancellationException) { throw e
                } catch (e: Exception) {
                    c.pollEvents = false
                    activeListener?.onTransferStatus("照片事件读取失败：${e.message}")
                }
            }
        }
    }

    /**
     * 空闲保活。
     *
     * 相机/路由器会把长时间没有命令的 TCP 连接悄悄回收；旧实现只在
     * `pollEvents=true` 时每 2 秒发一次 0x90C7，不支持该命令的机型事件通道
     * 会长时间空闲，随后第一次点击就报「连接已断开」。
     *
     * 这里在 `pollEvents=false` 时按 [keepAliveIntervalMs] 发最轻的 GetDeviceInfo(0x1001)：
     * 空闲时默认 60 秒，正在取景时整段跳过（画面数据本身就在保活）。
     * 它走同一把命令锁，不会和读图库/拍摄抢事务；失败就按真实掉线处理，
     * 交给自动连接逻辑重连，而不是让 UI 停在假连接状态。
     */
    private suspend fun keepAliveLoop(c: Connection) {
        var softFailures = 0
        while (connection === c && !c.command.isClosed) {
            // 取景流每帧都在传，本身就是保活；旧实现还会每 4 秒醒来发一次空操作，
            // 对相机和 Wi‑Fi 都是纯浪费。取景期间直接睡 30 秒，只负责观察会话是否还活着。
            if (_isLiveViewActive.value) {
                delay(30_000)
                continue
            }
            // 空闲时把间隔放到 60 秒以上，否则频繁 GetDeviceInfo 会让相机 Wi‑Fi 灯一直闪、白耗电。
            val interval = keepAliveIntervalMs.coerceIn(20_000L, 180_000L)
            delay(interval)
            if (connection !== c) return
            if (_isLiveViewActive.value) continue
            // 0x90C7 轮询本身就在保活；读图库/传图期间不要插命令，避免 0x201F。
            // 受限会话（待配对 / 电脑占用）也要保活：只发白名单里的 0x1001，
            // 否则相机在没人喂数据时会休眠关 Wi‑Fi，表现为「时不时断开」。
            if (c.pollEvents || storageBusy) continue
            val failLimit = if (c.restricted) 5 else 3
            try {
                val result = operation(0x1001, expected = c)
                val code = result.response.code
                if (code == 0x2019 || code == 0xA004) {
                    // DeviceBusy / 相机忙不是掉线，等下一轮即可。
                    c.trace?.note("${c.label} KEEPALIVE_BUSY code=0x${code.toString(16)}")
                    softFailures = 0
                    continue
                }
                if (code != 0x2001) {
                    softFailures++
                    c.trace?.note("${c.label} KEEPALIVE_SOFT_FAIL code=0x${code.toString(16)} streak=$softFailures")
                    if (softFailures >= failLimit) {
                        transportFailed(c, "保活失败：0x${code.toString(16)}")
                        return
                    }
                    delay(3000)
                    continue
                }
                softFailures = 0
                ioTimeoutStreak = 0
                c.trace?.note("${c.label} KEEPALIVE_OK")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (connection !== c) return
                // operation() 已经负责连续超时的计数；这里只做一轮延迟重试，不重复拆会话。
                softFailures++
                c.trace?.note("${c.label} KEEPALIVE_EXCEPTION streak=$softFailures ${e.message}")
                if (softFailures >= failLimit) {
                    transportFailed(c, "保活超时：${e.message}")
                    return
                }
                delay(3000)
            }
        }
    }

    private suspend fun receiveNewPhotos(c: Connection, listener: NikonEventListener?) {
        for (handle in c.photos) {
            if (connection !== c) return
            var resume = false
            try {
                if (!autoTransferJpeg || handle in c.deliveredPhotos) continue
                listener?.onTransferStatus("发现新照片，正在读取 JPG…")
                resume = _isLiveViewActive.value
                if (resume) stopForStorage(c)
                var info = operation(0x1008, intArrayOf(handle), expected = c)
                // ObjectAdded may arrive while the JPEG is still being written to the card.
                repeat(3) {
                    if (info.response.code == 0x2019) {
                        delay(350)
                        info = operation(0x1008, intArrayOf(handle), expected = c)
                    }
                }
                var name = "Nikon_${System.currentTimeMillis()}_${handle.toUInt()}.jpg"
                if (info.response.code == 0x2001) {
                    val metadata = NikonPhotoEvents.objectName(info.data)
                    if (!metadata.isNullOrBlank()) name = metadata
                } else if (info.response.code != 0x200f) throw CameraResponse(info.response.code)
                val ext = name.substringAfterLast('.', "").lowercase()
                val isRawName = ext in setOf("nef", "nrw", "dng")
                val isVideoName = ext in setOf("mov", "mp4")
                // 视频不把整段读进内存：交给 ViewModel 按 handle 流式写盘。
                if (isVideoName) {
                    if (!autoTransferVideo) {
                        listener?.onTransferStatus("视频自动下载未开启，已跳过：$name")
                        c.pendingPhotos.remove(handle)
                        continue
                    }
                    listener?.onTransferStatus("视频已入列，正在保存：$name")
                    listener?.onAutoVideoReceived(name, handle)
                    c.deliveredPhotos.add(handle)
                    if (c.deliveredPhotos.size > 256) c.deliveredPhotos.remove(c.deliveredPhotos.first())
                    listener?.onTransferStatus("已接收：$name；保存进度见成片面板")
                    c.pendingPhotos.remove(handle)
                    continue
                }
                if (isRawName && !autoTransferRawFormat) {
                    listener?.onTransferStatus("自动下载设置不收 RAW，已跳过：$name")
                    c.pendingPhotos.remove(handle)
                    continue
                }
                if (!isRawName && !autoTransferJpegFormat) {
                    listener?.onTransferStatus("自动下载设置不收 JPG，已跳过：$name")
                    c.pendingPhotos.remove(handle)
                    continue
                }
                // Some STA profiles deny metadata: try the specific newly announced object only.
                var photo = operation(0x1009, intArrayOf(handle), expected = c)
                repeat(2) {
                    if (photo.response.code == 0x2019) {
                        delay(350)
                        photo = operation(0x1009, intArrayOf(handle), expected = c)
                    }
                }
                if (photo.response.code == 0x200f) {
                    throw IOException("相机拒绝读取新照片；请检查机身“连接到计算机→选项→自动上传”")
                }
                if (photo.response.code != 0x2001) throw CameraResponse(photo.response.code)
                if (!autoTransferJpeg || connection !== c) continue
                val isJpeg = NikonPhotoEvents.isJpeg(photo.data)
                val isRaw = isRawName
                when {
                    isJpeg -> {
                        if (!autoTransferJpegFormat) continue
                        listener?.onTransferStatus("JPG 已下载，正在保存…")
                        listener?.onAutoJpegReceived(name, photo.data)
                    }
                    isRaw -> {
                        if (!autoTransferRawFormat) continue
                        listener?.onTransferStatus("RAW 已下载，正在保存…")
                        listener?.onAutoRawReceived(name, photo.data)
                    }
                    else -> {
                        listener?.onTransferStatus("新文件不是 JPG/RAW，已跳过：$name")
                        continue
                    }
                }
                c.deliveredPhotos.add(handle)
                if (c.deliveredPhotos.size > 256) c.deliveredPhotos.remove(c.deliveredPhotos.first())
                // Nikon SDRAM may reuse its handle for the next exposure.
                if ((handle ushr 16) == 0xffff) c.deliveredPhotos.remove(handle)
                c.trace?.note("${c.label} AUTO_FILE_ACCEPTED handle=$handle bytes=${photo.data.size}")
                listener?.onTransferStatus("已接收：$name；保存进度见成片面板")
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) {
                c.trace?.note("${c.label} AUTO_FILE_FAILED handle=$handle ${e.message}")
                listener?.onTransferStatus("自动回传失败：${e.message}")
                listener?.onLog("自动回传失败：${e.message}")
            } finally {
                c.pendingPhotos.remove(handle)
                if (resume && connection === c && _isConnected.value) startLiveView()
            }
        }
    }

    private suspend fun ready(c: Connection) {
        repeat(40) {
            val response = operation(OP_NIKON_DEVICE_READY.toInt() and 0xffff, expected = c).response.code
            if (response == 0x2001 || response == 0x2005) return
            if (response != 0x2019) throw CameraResponse(response)
            delay(25)
        }
        throw IOException("相机持续忙碌")
    }

    fun startLiveView() {
        val c = connection ?: return
        // 用户打开监视才置 true；控制操作临时停帧不会改变这个意图。
        liveViewRequested = true
        if (c.restricted) {
            activeListener?.onLog("当前受限会话不发送取景命令，请先完成配对验证")
            return
        }
        if (!_isConnected.value) return
        scope.launch {
            liveControl.withLock {
                if (connection !== c || liveViewJob?.isActive == true) return@withLock
                beginWifiBoost("实时取景")
                _isLiveViewActive.value = true
                liveViewJob = scope.launch { runLiveView(c) }
            }
        }
    }

    private suspend fun runLiveView(c: Connection) = coroutineScope {
        val frames = Channel<ByteArray>(Channel.CONFLATED)
        val received = AtomicLong(); val decoded = AtomicLong(); val bytes = AtomicLong()
        val requestNanos = AtomicLong(); val decodeNanos = AtomicLong()
        var width = 0; var height = 0
        val decoder = launch(Dispatchers.Default) {
            // 两块缓冲交替复用：第 N 帧写 B 时，A 还在屏幕上（或刚被换下），不会边画边改。
            // 之前每帧新建位图，标准档 RGB_565 也有 3.5MB/帧、15fps 就是 50MB/s 的分配，
            // 长时间监看时 GC 抖动比解码本身更伤帧率。
            val buffers = arrayOfNulls<Bitmap>(2)
            var slot = 0
            for (jpeg in frames) {
                val start = System.nanoTime()
                val options = LiveViewQuality.decodeOptions()
                val prev = buffers[slot]
                var bitmap: Bitmap? = null
                if (prev != null && !prev.isRecycled && prev.width > 0) {
                    // 尺寸/配置不一致时 BitmapFactory 会拒绝复合并抛异常，此时清掉重解一次。
                    options.inBitmap = prev
                    options.inMutable = true
                    bitmap = runCatching {
                        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, options)
                    }.getOrNull()
                    if (bitmap == null) options.inBitmap = null
                }
                if (bitmap == null) {
                    bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, options) ?: continue
                }
                buffers[slot] = bitmap
                slot = 1 - slot
                decodeNanos.addAndGet(System.nanoTime() - start)
                decoded.incrementAndGet()
                width = bitmap.width; height = bitmap.height
                if (connection === c && _isLiveViewActive.value) _liveViewBitmap.value = bitmap
            }
        }
        val reporter = launch {
            var lastReceived = 0L; var lastDecoded = 0L; var lastBytes = 0L
            var lastRequest = 0L; var lastDecode = 0L; var lastTime = System.nanoTime()
            while (isActive) {
                delay(1000)
                val now = System.nanoTime(); val seconds = (now - lastTime) / 1e9
                val r = received.get(); val d = decoded.get(); val b = bytes.get()
                val rq = requestNanos.get(); val dq = decodeNanos.get()
                if (connection === c) _metrics.value = LiveMetrics(
                    (r-lastReceived)/seconds, (d-lastDecoded)/seconds,
                    (b-lastBytes).toDouble()/(r-lastReceived).coerceAtLeast(1)/1024,
                    (b-lastBytes)/seconds/1_000_000,
                    (rq-lastRequest).toDouble()/(r-lastReceived).coerceAtLeast(1)/1e6,
                    (dq-lastDecode).toDouble()/(d-lastDecoded).coerceAtLeast(1)/1e6,
                    width, height, (r-d-1).coerceAtLeast(0))
                if (connection === c) c.trace?.note("${c.label} LIVE_METRICS ${_metrics.value}")
                lastReceived=r; lastDecoded=d; lastBytes=b; lastRequest=rq; lastDecode=dq; lastTime=now
            }
        }
        var level = 0
        try {
            // 先决条件按「是否接管相机」分两条路：
            // - 接管：完整 0x9435(1)/0x90C2(1)/0xD1A6=0，机身进入遥控界面；
            // - 不接管（默认）：绝不动 0x9435/0x90C2，先直接 0x9201，取不到帧再逐级升级，
            //   这样相机屏幕仍然显示实时画面，也不会弹「已连接至智能设备」。
            level = prepareLiveView(c)
            ready(c)
            var retries = 0
            var reactivations = 0
            var badImages = 0
            // 取图命令按机型档案选：Z 系优先 0x9428（GetLiveViewImageEx），
            // 档案标为 LEGACY_ONLY 的机身（单反、Nikon 1 等）直接用 0x9203。
            var frameCommand = c.protocol.firstLiveViewOpcode
            while (isActive && connection === c && _isLiveViewActive.value) {
                val start = System.nanoTime()
                val result = operation(frameCommand, expected = c)
                when (result.response.code) {
                    0x2001 -> {
                        retries = 0
                        val raw = result.data
                        if (received.get() == 0L) {
                            Log.i(TAG, "LIVEVIEW_FIRST_FRAME cmd=0x${"%04X".format(frameCommand)} bytes=${raw.size}")
                            DoukLog.i("LiveView", "FIRST_FRAME", "cmd" to "0x%04X".format(frameCommand), "bytes" to raw.size)
                        }
                        var begin = -1
                        for (i in 0 until raw.size-1) {
                            if (raw[i] == 0xff.toByte() && raw[i+1] == 0xd8.toByte()) { begin=i; break }
                        }
                        var end = -1
                        // Search backward: EXIF thumbnails may contain an earlier EOI marker.
                        for (i in raw.size-2 downTo (begin+2).coerceAtLeast(0)) {
                            if (raw[i] == 0xff.toByte() && raw[i+1] == 0xd9.toByte()) { end=i+2; break }
                        }
                        if (begin < 0 || end <= begin) {
                            if (++badImages >= 10) {
                                // 【实测对齐】0x9428 回 0x2001 但载荷无效（无 JPEG SOI/EOI）时，
                                // 先切 0x9203 再试而不是直接判死——部分机身 0x9428 会返回空/垃圾载荷。
                                if (frameCommand == 0x9428) {
                                    DoukLog.w("LiveView", "INVALID_PAYLOAD_FALLBACK",
                                        "from" to "0x9428", "to" to "0x9203", "badImages" to badImages)
                                    frameCommand = 0x9203
                                    badImages = 0
                                    continue
                                }
                                throw IOException("相机连续返回无效取景图像")
                            }
                            delay(10); continue
                        }
                        badImages=0
                        val jpeg = raw.copyOfRange(begin, end)
                        requestNanos.addAndGet(System.nanoTime()-start)
                        received.incrementAndGet(); bytes.addAndGet(jpeg.size.toLong())
                        frames.trySend(jpeg)
                        _connectionStage.value = "实时取景中"
                        // 按画质档位限帧：以前是「相机吐多快就拉多快」，Wi‑Fi 射频、
                        // JPEG 解码和屏幕三边一起满负荷跑，机身和手机都热、电量掉得飞快。
                        // 现在补足到目标帧率的时间就睡，多余的帧不再请求。
                        val budgetNs = 1_000_000_000L / LiveViewQuality.targetFps().coerceAtLeast(1)
                        val spent = System.nanoTime() - start
                        if (spent < budgetNs) delay((budgetNs - spent) / 1_000_000L)
                        yield()
                    }
                    0x2019, 0xa004 -> {
                        if (++retries > 100) throw IOException("相机持续忙碌，取景已暂停")
                        delay(20)
                    }
                    0xa00b -> {
                        if (++reactivations > 3) throw IOException("相机无法保持取景状态")
                        // 只有支持 0x9428 的档案才升级命令；LEGACY_ONLY 的机身升上去只会再被拒一次
                        if (frameCommand == 0x9203 && c.protocol.allowsExtendedLiveView) {
                            frameCommand = 0x9428
                            continue
                        }
                        val restarted = operation(0x9201, expected = c).response.code
                        if (restarted != 0x2001 && restarted != 0x2019) throw CameraResponse(restarted)
                        ready(c)
                    }
                    else -> {
                        // 0x9428 不被这台机器支持时换成 0x9203 再试，两者都失败才算错误
                        if (received.get() == 0L) {
                            Log.w(TAG, "LIVEVIEW_FRAME_FAIL cmd=0x${"%04X".format(frameCommand)} -> 0x${"%04X".format(result.response.code)} bytes=${result.data.size}")
                            DoukLog.w("LiveView", "FRAME_FAIL", "cmd" to "0x%04X".format(frameCommand),
                                "code" to "0x%04X".format(result.response.code), "bytes" to result.data.size)
                        }
                        if (frameCommand == 0x9428 && result.response.code != 0x2001) {
                            frameCommand = 0x9203
                            continue
                        }
                        throw CameraResponse(result.response.code)
                    }
                }
            }
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) {
            if (connection === c) {
                _connectionStage.value = "已连接，取景失败：${e.message}"
                activeListener?.onLog(_connectionStage.value)
            }
        } finally {
            frames.close(); decoder.cancel(); reporter.cancel()
            if (connection === c) {
                _isLiveViewActive.value = false
                runCatching { endLiveViewSession(c, level) }
            }
            endWifiBoost("实时取景")
        }
    }

    /**
     * 取景前的准备，返回真正用上的方案：
     * 0 = 纯取景（机身屏幕照常显示，默认）、3 = 完整接管（用户主动点「接管相机」）。
     *
     * 与同类实现的取景流程对齐：默认路径只发
     * StartLiveView(0x9201) 再抓一帧验证，不再额外写 0x1016(0xD1A6)、也不先切 0x90C2/0x9435。
     * 那两步会改动机身设置，而且在 Z 6 Ⅱ 上常常直接超时，把「取景失败」变成一条长尾请求。
     * 机身真不放行时，让用户在监视页点「接管相机」走 plan 3。
     */
    private suspend fun prepareLiveView(c: Connection): Int {
        if (takeoverHostControl) {
            enterHostControl(c)
            val code = startLiveViewOp(c)
            DoukLog.i("LiveView", "PREP", "plan" to 3, "code" to "0x%04X".format(code))
            if (code != 0x2001 && code != 0x2019) throw CameraResponse(code)
            return 3
        }
        // 【实测对齐】无线监看依赖 Remote 曝光模式：先把 0x500E 切到 0x8012，
        // 否则 Z 系新固件下 0x9201 会「假成功」（回 0x2001 但机身不出帧）。
        // 备份原值，endLiveViewSession 恢复；失败不致命（相机可能已在遥控模式）。
        savedExposureProgram = runCatching {
            getDevicePropValue(PROP_EXPOSURE_PROGRAM)?.takeIf { it.isNotEmpty() }?.copyOf()
        }.getOrNull()
        val remoteOk = runCatching {
            setDevicePropValue(PROP_EXPOSURE_PROGRAM, byteArrayOf(0x12, 0x80.toByte()))
        }.getOrDefault(false)
        DoukLog.i("LiveView", "REMOTE_MODE", "prop" to "0x500E", "value" to "0x8012",
            "code" to if (remoteOk) "0x2001" else "rejected", "saved" to (savedExposureProgram != null))
        if (remoteOk) delay(300)  // 等待相机完成模式切换（实测 ~250ms）
        if (startAndProbeRetry(c, 0)) return 0
        // 逐级升级的第二档：把取景选择器 0xD1A6 写成 0。
        // Z 系（含 Z50II 固件实测）的取景链路里，0xD1A6=0 是把取景画面交给主机的一环；
        // 之前整条删掉后，Z 6 Ⅱ 上只剩「0x9201 + 抓帧」一条路，抓不到帧就无解。
        // 这条属性在部分机身会一直等到超时，所以只给 3 秒：不认就立刻放弃，绝不拖成 30 秒长尾请求。
        val selector = runCatching {
            operation(0x1016, intArrayOf(0xd1a6), byteArrayOf(0), expected = c, timeoutMs = 3_000L).response.code
        }.getOrNull()
        DoukLog.i("LiveView", "SELECTOR", "prop" to "0xD1A6", "value" to 0, "code" to "0x%04X".format(selector ?: -1))
        if (startAndProbeRetry(c, 1)) return 1
        // 日志实证：Z 6_Ⅱ 在 Auto/Scene 档（0x500E=32784，writable=false）下机身不放行取景。
        // 提示里把「切曝光模式」放在最前面，比「接管相机」更可能直接解决问题。
        throw IOException("相机未放行取景：请先把相机曝光模式拨到 P/S/A/M 档（当前自动档下机身锁定取景输出），再点重试；仍不行再点「接管相机」")
    }

    /** 取景期间备份的 0x500E 原值；null = 没备份过（读取失败或没写过 Remote 模式）。 */
    @Volatile private var savedExposureProgram: ByteArray? = null

    /** 恢复 0x500E 原值（没备份过就不动）。 */
    private suspend fun restoreExposureProgram(c: Connection) {
        val saved = savedExposureProgram ?: return
        savedExposureProgram = null
        runCatching { setDevicePropValue(PROP_EXPOSURE_PROGRAM, saved) }
            .onFailure { DoukLog.w("LiveView", "EXPOSURE_RESTORE_FAIL", "error" to (it.message ?: "?")) }
    }

    /**
     * 【实测对齐】0x9201 假成功闭环：每轮都重发 0x9201（相机假成功/状态回退后，
     * 重发才有效），成功后等 300ms 再拉一帧验真；DeviceBusy 用 0x90C8 等待。
     * 最多 6 轮（实测上限）。
     */
    private suspend fun startAndProbeRetry(c: Connection, plan: Int): Boolean {
        repeat(6) { attempt ->
            val code = startLiveViewOp(c)
            DoukLog.i("LiveView", "PREP", "plan" to plan, "attempt" to attempt + 1, "code" to "0x%04X".format(code))
            when {
                code == 0x2001 || code == 0x2019 -> {
                    delay(300)  // StartLiveView 成功后等相机完成切换（实测 ~250ms）再验帧
                    if (probeFrame(c)) return true
                    // 假成功：下一轮重发 0x9201
                    DoukLog.w("LiveView", "PROBE_MISS_RETRY", "plan" to plan, "attempt" to attempt + 1)
                }
                code < 0 -> return false  // 命令本身失败（超时/异常），交给上一级
                code != 0x2019 && code != 0xA00B -> {
                    // 明确拒绝（非忙碌类）：重试无意义
                    DoukLog.w("LiveView", "START_REJECTED", "plan" to plan, "code" to "0x%04X".format(code))
                    return false
                }
                else -> {
                    // DeviceBusy：等相机就绪再进下一轮
                    runCatching { ready(c) }
                }
            }
        }
        return false
    }

    /** 拉一帧验证取景真的出了图（档案允许时 0x9428 优先，0x9203 兜底；载荷 >512 字节才算数）。 */
    private suspend fun probeFrame(c: Connection): Boolean {
        var probe = runCatching { operation(c.protocol.firstLiveViewOpcode, expected = c, timeoutMs = 4_000L) }.getOrNull()
        if (probe == null || probe.response.code != 0x2001 || probe.data.size <= 512) {
            if (c.protocol.allowsExtendedLiveView) {
                val alt = runCatching { operation(0x9203, expected = c, timeoutMs = 4_000L) }.getOrNull()
                if (alt != null && alt.response.code == 0x2001 && alt.data.size > 512) probe = alt
            }
        }
        val ok = probe != null && probe.response.code == 0x2001 && probe.data.size > 512
        DoukLog.i("LiveView", "PROBE", "code" to "0x%04X".format(probe?.response?.code ?: -1),
            "bytes" to (probe?.data?.size ?: 0))
        return ok
    }

    /** 发 0x9201 并返回响应码（0x2001 = OK，0x2019 = DeviceBusy 也算接受）。 */
    private suspend fun startLiveViewOp(c: Connection): Int =
        runCatching { operation(0x9201, expected = c).response.code }.getOrDefault(-1)

    /** 收尾：只停取景；接管过机身才把控制权/应用模式还回去。 */
    private suspend fun endLiveViewSession(c: Connection, level: Int) {
        runCatching { operation(0x9202, expected = c) }
        // 【实测对齐】恢复启动前备份的 0x500E 曝光模式，避免相机卡在 Remote 模式
        // 导致后续下载/机身操作被拒。
        restoreExposureProgram(c)
        if (level >= 3 || takeoverHostControl) {
            leaveHostControl(c)
            return
        }
        if (level >= 2) runCatching { operation(0x9435, intArrayOf(0), expected = c) }
        if (level >= 1) {
            runCatching { operation(0x90c2, intArrayOf(0), expected = c) }
            runCatching { operation(0x1016, intArrayOf(0xd1a6), byteArrayOf(1), expected = c) }
        }
        c.trace?.note("${c.label} LIVEVIEW_END plan=$level")
    }

    /** 进入尼康主机控制：0x9435(1) → 0x90C2(1) → 0xD1A6=0（老机型不支持时静默跳过）。 */
    private suspend fun enterHostControl(c: Connection) {
        runCatching { operation(0x9435, intArrayOf(1), expected = c) }
        runCatching { operation(0x90c2, intArrayOf(1), expected = c) }
        runCatching {
            operation(0x1016, intArrayOf(0xd1a6), byteArrayOf(0), expected = c)
        }
        c.trace?.note("${c.label} HOST_CONTROL_ENTER")
    }

    /** 退出取景并把控制权还给机身：0x9202 → 0x9435(0) → 0x90C2(0) → 0xD1A6=1。 */
    private suspend fun leaveHostControl(c: Connection) {
        runCatching { operation(0x9202, expected = c) }
        runCatching { operation(0x9435, intArrayOf(0), expected = c) }
        runCatching { operation(0x90c2, intArrayOf(0), expected = c) }
        runCatching { operation(0x1016, intArrayOf(0xd1a6), byteArrayOf(1), expected = c) }
        c.trace?.note("${c.label} HOST_CONTROL_LEAVE")
    }

    private suspend fun pauseFrames() {
        liveControl.withLock {
            _isLiveViewActive.value = false
            liveViewJob?.cancelAndJoin()
            liveViewJob = null
        }
    }

    fun stopLiveView() {
        // 先落下「用户不想再取景」的意图，避免 withFramesPaused 的 finally 又把它拉起来。
        liveViewRequested = false
        _isLiveViewActive.value = false
        // 退出监视后把最后一帧也释放掉，45MP/长时间取景不会一直攥着几十 MB。
        _liveViewBitmap.value = null
        val c = connection ?: return
        scope.launch {
            liveControl.withLock {
                _isLiveViewActive.value = false
                liveViewJob?.cancelAndJoin(); liveViewJob = null
                if (connection === c) runCatching { operation(0x9202, expected = c) }
                // 关掉监视就把控制权还给机身，否则机身上的按键/拨盘一直是「被应用接管」的状态。
                // 没接管过就不去碰 0x9435/0x90C2，机身屏幕本来就还在显示。
                if (connection === c) endLiveViewSession(c, 0)
                if (connection === c) _connectionStage.value = "已连接，取景已暂停"
            }
        }
    }

    /**
     * 取景进行中的控制操作：先把 0x9202 停掉取景事务，做完再重新开始取景。
     * 尼康在取景事务里会直接拒写属性（回 0x2019），所以监视中也要能控机。
     */
    suspend fun <T> withFramesPaused(block: suspend () -> T): T {
        val c = connection ?: return block()
        val wasActive = _isLiveViewActive.value
        if (!wasActive) return block()
        pauseFrames()
        runCatching { operation(0x9202, expected = c) }
        // 停帧后机身要回到 ready 状态才肯写属性
        runCatching { ready(c) }
        return try {
            block()
        } finally {
            // 只有用户还想要取景才恢复；不能因为「刚才在取景」就把用户已经关掉的监视重新打开。
            if (_isConnected.value && connection === c && liveViewRequested && !_isLiveViewActive.value) {
                startLiveView()
            }
        }
    }

    /** 进入尼康主机控制（应用接管相机）：0x9435(1) → 0x90C2(1) → 0xD1A6=0 */
    suspend fun takeOverHostControl(): Boolean = withContext(Dispatchers.IO) {
        val c = connection ?: return@withContext false
        val code = runCatching { operation(0x9435, intArrayOf(1), expected = c).response.code }.getOrNull()
        DoukLog.i("NikonPtp", "TAKE_OVER", "mode" to "0x%04X".format(code ?: -1))
        enterHostControl(c)
        code == 0x2001 || code == 0x2005
    }

    /** 退出尼康主机控制，把控制权还给机身（机身按键、拨盘恢复正常） */
    suspend fun releaseHostControl(): Boolean = withContext(Dispatchers.IO) {
        val c = connection ?: return@withContext false
        leaveHostControl(c)
        DoukLog.i("NikonPtp", "HOST_CONTROL_RELEASE")
        true
    }

    /** 读字符串属性（PTP 字符串：1 字节字符数 + UTF-16LE），用于版权/作者回读 */
    suspend fun readPropAsString(propCode: Int): String? = withContext(Dispatchers.IO) {
        val c = connection ?: return@withContext null
        try {
            val data = operation(0x1015, intArrayOf(propCode), expected = c).data
            if (data.isEmpty()) return@withContext null
            val count = data[0].toInt().coerceAtLeast(0)
            val usable = minOf(count * 2, data.size - 1)
            if (usable <= 0) return@withContext null
            String(data, 1, usable, Charsets.UTF_16LE).trim()
        } catch (e: Exception) {
            DoukLog.w("Prop", "READ_STRING_FAIL", "prop" to "0x%04X".format(propCode), "error" to (e.message ?: "?"))
            null
        }
    }
    private fun control(code: Int, params: IntArray = intArrayOf()) {
        val c = connection ?: return
        scope.launch {
            try {
                // 取景进行中先停取景事务再发命令，否则尼康会直接回 0x2019（DeviceBusy）
                val paused = _isLiveViewActive.value
                if (paused) {
                    pauseFrames()
                    runCatching { operation(0x9202, expected = c) }
                    runCatching { ready(c) }
                }
                val result = operation(code, params, expected = c)
                if (result.response.code != 0x2001) throw CameraResponse(result.response.code)
                if (paused && _isConnected.value && connection === c) startLiveView()
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) {
                activeListener?.onLog("操作失败：${e.message}")
                if (_isConnected.value && connection === c) startLiveView()
            }
        }
    }
    /** 相机存储卡容量（PTP GetStorageIDs + GetStorageInfo 真实返回）。 */
    data class StorageCapacity(val freeBytes: Long, val totalBytes: Long, val freeImages: Int)

    /**
     * 【实测对齐】存储容量读取协议修复：
     * 1. 遍历**所有**存储 ID（Z 6_II 双卡槽日志实证返回 65536,131073 两个），
     *    旧逻辑只读第一个 —— 第一槽无卡时整个容量变 null，设备页永远「存储 未上报」。
     * 2. 跳过无效卡：maxCapacity <= 0 或 == 0xFFFFFFFF（同类实现同口径）。
     * 3. 0x1005 对无卡槽返回 0x2013（存储不可用），按实测结论：这不是「忙」，
     *    不重试，跳过该槽继续读下一张。
     * 4. 解析口径与实测字段一致：
     *    u16 storageType / u16 filesystemType / u16 accessCapability / u64 max / u64 free / u32 freeImages。
     */
    suspend fun readStorageCapacity(): StorageCapacity? = withContext(Dispatchers.IO) {
        val c = connection ?: return@withContext null
        runCatching {
            val ids = parseU32Array(operation(0x1004, expected = c).data)
            if (ids.isEmpty()) return@runCatching null
            var totalBytes = 0L
            var freeBytes = 0L
            var freeImages = 0
            var cardCount = 0
            ids.forEach { storageId ->
                val info = try {
                    operation(0x1005, intArrayOf(storageId), expected = c).data
                } catch (e: CameraResponse) {
                    // 0x2013 StoreNotAvailable：该槽没插卡，跳过（实测：重试等不来结果）
                    if (e.code == 0x2013) return@forEach else throw e
                }
                if (info.size < 26) return@forEach
                val ib = ByteBuffer.wrap(info).order(ByteOrder.LITTLE_ENDIAN)
                ib.short; ib.short; ib.short // storageType / filesystemType / accessCapability
                val max = ib.long
                val free = ib.long
                val images = ib.int
                // 无效卡（未插 / 未挂载）：max 为 0 或全 F，实测同样跳过
                if (max <= 0L || max == 0xFFFFFFFFL) return@forEach
                totalBytes += max
                freeBytes += free.coerceIn(0L, max)
                freeImages += images.coerceAtLeast(0)
                cardCount++
            }
            if (cardCount == 0) return@runCatching null
            StorageCapacity(freeBytes, totalBytes, freeImages)
        }.getOrNull()
    }

    /**
     * 【实测对齐】缩略图专用道：命令通道全局串行且 Mutex 先到先服务，
     * 相册网格能同时排 3 张缩略图（Semaphore(3)），一张卡住就占住命令队列 45 秒，
     * 期间 LiveView 帧（0x9203 只给 4 秒）全部超时——这就是「图库和监视一起坏」的联动机制。
     * 收敛成「同时在途一张」+ 5 秒兜底超时后，帧循环最多被一张挡住。
     */
    private val thumbLane = Mutex()

    /** 缩略图单请求兜底超时：0x90C4 高清缩略图可达数百 KB，正常远快于该上限。 */
    private val THUMB_OP_TIMEOUT_MS = 5_000L

    /**
     * 能力表为空时（少数旧机身不完整上报）仍允许尝试；一旦拿到了能力表，
     * 未公布的操作就不发，避免拿 0x90C4/0x100A 去撞 0x2005/0x201F。
     */
    private fun operationAdvertised(c: Connection, opcode: Int): Boolean =
        c.operations.isEmpty() || opcode in c.operations

    /** 读取机身照片的大缩略图（尼康厂商操作 0x90C4，约 1600×1200，比 0x100A 清晰）。 */
    suspend fun readBigThumbnail(handle: Int): ByteArray? = withContext(Dispatchers.IO) {
        val c = connection ?: return@withContext null
        if (!operationAdvertised(c, 0x90C4)) {
            DoukLog.i("Storage", "THUMB_OP_UNSUPPORTED", "op" to "0x90C4", "handle" to handle)
            return@withContext null
        }
        thumbLane.withLock {
            runCatching {
                val r = operation(0x90C4, intArrayOf(handle), expected = c, timeoutMs = THUMB_OP_TIMEOUT_MS)
                if (r.response.code == 0x2001 && r.data.isNotEmpty()) r.data else null
            }.getOrNull()
        }
    }

    /** 读取机身照片缩略图（GetThumb 0x100A，Wi‑Fi PTP/IP 通道）。 */
    suspend fun readThumbnail(handle: Int): ByteArray? = withContext(Dispatchers.IO) {
        val c = connection ?: return@withContext null
        if (!operationAdvertised(c, 0x100A)) {
            DoukLog.i("Storage", "THUMB_OP_UNSUPPORTED", "op" to "0x100A", "handle" to handle)
            return@withContext null
        }
        thumbLane.withLock {
            runCatching {
                val r = operation(0x100A, intArrayOf(handle), expected = c, timeoutMs = THUMB_OP_TIMEOUT_MS)
                if (r.response.code == 0x2001) r.data else null
            }.getOrNull()
        }
    }

    fun triggerCapture() = control(0x9207, intArrayOf(-1, 0))    fun triggerAf() = control(0x90c1)

    /**
     * 点哪对哪：0x9205 ChangeAfArea 的两个参数是**传感器像素坐标**（不是取景 JPEG 的
     * 640×480，也不是 0..1000），所以按机身型号的传感器分辨率换算，再发 0x90C1 驱动一次对焦。
     * 参考实测（PiCamControl / libgphoto2）：changeafarea 只写不回读，坐标必须是 sensor 像素。
     */
    fun setFocusPoint(normX: Float, normY: Float) {
        val c = connection ?: return
        val nx = normX.coerceIn(0f, 1f)
        val ny = normY.coerceIn(0f, 1f)
        val x = (nx * sensorWidthPx).toInt()
        val y = (ny * sensorHeightPx).toInt()
        scope.launch {
            try {
                var code = -1
                repeat(6) { attempt ->
                    val r = runCatching { operation(0x9205, intArrayOf(x, y), expected = c) }.getOrNull()
                    code = r?.response?.code ?: -1
                    // 取景事务抢着命令通道时相机回 DeviceBusy，等一拍再发，不算失败
                    if (code == 0x2019 || code == 0xa004) { delay(60); return@repeat }
                    return@repeat
                }
                DoukLog.i("Focus", "CHANGE_AF_AREA", "x" to x, "y" to y,
                    "sensor" to "${sensorWidthPx}x${sensorHeightPx}", "code" to "0x%04X".format(code))
                if (code == 0x2001) {
                    // 区域挪好后再驱动一次 AF，否则只挪框不对焦
                    val af = runCatching { operation(0x90c1, expected = c) }.getOrNull()
                    DoukLog.i("Focus", "AF_DRIVE", "code" to "0x%04X".format(af?.response?.code ?: -1))
                    if (af != null && af.response.code != 0x2001) {
                        activeListener?.onLog("对焦驱动失败：0x${"%04X".format(af.response.code)}")
                    }
                } else {
                    activeListener?.onLog("对焦点下发失败：0x${"%04X".format(code)}")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                activeListener?.onLog("对焦点下发失败：${e.message}")
            }
        }
    }
    fun toggleMovieRecord(startRecord: Boolean) = control(if (startRecord) 0x920a else 0x920b)

    /**
     * 录像开/停，同步等机身真实响应再返回成功与否。
     * 以前是即发即忘，指令被机身拒绝时 UI 状态照样翻转，快门钮会卡在录制态的方块。
     */
    suspend fun toggleMovieRecordSync(startRecord: Boolean): Boolean = withContext(Dispatchers.IO) {
        val c = connection ?: return@withContext false
        val code = if (startRecord) 0x920a else 0x920b
        try {
            // 尼康的录像开关要在取景开着时发；无参和带参两种写法都试，机身回「忙」再停取景重试。
            val attempts = if (startRecord) listOf(intArrayOf(), intArrayOf(1))
                           else listOf(intArrayOf(), intArrayOf(0))
            for ((i, p) in attempts.withIndex()) {
                val r = runCatching { operation(code, p, expected = c) }.getOrNull()
                val rc = r?.response?.code
                DoukLog.d("Rec", if (i == 0) "MOVIE_REC_TRY" else "MOVIE_REC_TRY2",
                    "start" to startRecord.toString(), "params" to p.size.toString(), "code" to "0x%04X".format(rc ?: 0))
                if (rc == 0x2001) { lastResponseCode = 0x2001; return@withContext true }
                lastResponseCode = rc ?: 0
            }
            val firstCode = lastResponseCode
            val paused = _isLiveViewActive.value
            if (paused) {
                pauseFrames()
                runCatching { operation(0x9202, expected = c) }
                runCatching { ready(c) }
                val r = runCatching { operation(code, expected = c) }.getOrNull()
                val rc = r?.response?.code
                DoukLog.d("Rec", "MOVIE_REC_NOLV", "start" to startRecord.toString(), "code" to "0x%04X".format(rc ?: 0))
                lastResponseCode = rc ?: 0
                if (_isConnected.value && connection === c) runCatching { startLiveView() }
                if (rc == 0x2001) return@withContext true
            }
            DoukLog.w("Rec", "MOVIE_REC_REJECT", "start" to startRecord.toString(), "code" to "0x%04X".format(firstCode))
            false
        } catch (e: Exception) {
            DoukLog.w("Rec", "MOVIE_REC_FAIL", "start" to startRecord.toString(), "error" to (e.message ?: "?"))
            if (_isConnected.value && connection === c) runCatching { startLiveView() }
            false
        }
    }

    fun rememberOriginalCompression(value: Long, version: Long) = synchronized(lifecycle) {
        sessionFor(version)
        val key = "compression_$cameraIdentity"
        if (preferences?.contains(key) != true && preferences?.edit()?.putLong(key, value)?.commit() != true)
            throw IOException("无法保存原始压缩值，已取消修改")
    }
    fun originalCompression(): Long? {
        val key = "compression_$cameraIdentity"
        return if (preferences?.contains(key) == true) preferences?.getLong(key, 0) else null
    }
    fun clearOriginalCompression() { preferences?.edit()?.remove("compression_$cameraIdentity")?.apply() }

    private fun sessionFor(version: Long): Connection = synchronized(lifecycle) {
        if (version != generation) throw IOException("连接已更换，取消旧会话的压缩设置")
        connection ?: throw IOException("相机已断开")
    }
    private suspend fun stopForStorage(c: Connection) {
        pauseFrames()
        val stopped = operation(0x9202, expected = c).response.code
        c.trace?.note("${c.label} STORAGE_END_LIVE_VIEW response=0x${stopped.toString(16)}")
        DoukLog.i("Storage", "END_LIVE_VIEW", "code" to "0x%04X".format(stopped))
        // 0x201F=事务被取消、0xA00B=本来就没在取景：都说明相机当前没有取景会话，直接往下走
        if (stopped != 0x2001 && stopped != 0xa00b && stopped != 0x201f) throw CameraResponse(stopped)
        try {
            ready(c)
        } catch (e: CameraResponse) {
            DoukLog.w("Storage", "READY_AFTER_STOP_FAIL", "code" to "0x%04X".format(e.code))
            if (e.code != 0x201f) throw e
        }
        _connectionStage.value = "正在读取 SD 卡，取景暂时停止"
    }
    // Protocol sequence corroborated by public PTP pairing records.
    // Z30 compatibility remains experimental; user must compare the camera's displayed code.
    /** 0x952B 发出后，机身落库 host profile 需要的窗口（对齐实测的 8.5s）。 */
    @Volatile private var pairingPreparedAtMs = 0L
    private val pairingSettleMs = 8500L

    /**
     * 配对全流程串行化：待配对态连接后不再自动抢跑，用户点「确认匹配」时一次做完
     * 0x952B → 落库窗口 → 0x935A。并发发两条注册/确认会被机身回绝，
     * 表现就是「相机屏幕已显示配对成功，App 却提示失败」。
     */
    private val pairingMutex = Mutex()
    @Volatile private var pairingDone = false

    /**
     * 0x9439：9 = 进入、13 = 退出机身的「智能设备配对模式」。
     * Z 系实测把这条当作 0x952B 的前置；跳过它直接发主机注册，
     * 机身会把请求当成陌生主机的越权操作，顺手把当前 AP 会话踢掉。
     */
    private suspend fun enterPairingMode(c: Connection): Int? = runCatching {
        operation(0x9439, intArrayOf(9), expected = c, timeoutMs = 3_000L).response.code
    }.getOrNull()

    private suspend fun exitPairingMode(c: Connection) {
        runCatching { operation(0x9439, intArrayOf(13), expected = c, timeoutMs = 3_000L) }
    }

    /**
     * 相机只公布 0x952B / 0x935A 一小撮命令（「连接至智能设备」的待配对态）时，
     * 用户点一次「确认匹配」，这里按 0x9439(9) → 0x952B → 落库 8.5s → 0x935A(0x2001) → 0x9439(13)
     * 一次做完，并用 [pairingMutex] 保证同一时刻只有一条配对流程。
     *
     * 不再按「AP 模式」一刀切：相机实际回的是受限能力集时，无论手机热点还是路由器，
     * 机身都在等主机注册；挡住它只会出现「相机说配对成功、App 说失败」。
     */
    suspend fun completePairingNow(): Int {
        val c = connection ?: throw IOException("会话已断开，请重新连接相机")
        if (!c.restricted && !c.hostRegistration) {
            throw IOException("相机当前已是完整权限，不需要配对")
        }
        return pairingMutex.withLock {
            if (pairingDone && !_pairingRequired.value) return@withLock 0x2001
            if (connection !== c) throw IOException("会话已断开，请重新连接相机")
            DoukLog.i("NikonPtp", "PAIR_BEGIN", "stage" to _connectionStage.value)
            val enter = enterPairingMode(c)
            DoukLog.i("NikonPtp", "PAIR_MODE_ENTER", "code" to "0x%04X".format(enter ?: -1))
            if (enter != 0x2001 && enter != 0x2005) return@withLock (enter ?: -1)
            val req = runCatching {
                operation(0x952b, expected = c, timeoutMs = 6_000L).response.code
            }.getOrElse { e ->
                DoukLog.e("NikonPtp", "PAIR_REQUEST_FAIL", "error" to (e.message ?: ""))
                throw e
            }
            DoukLog.i("NikonPtp", "PAIR_REQUEST", "code" to "0x%04X".format(req))
            if (req != 0x2001) {
                exitPairingMode(c)
                return@withLock req
            }
            withContext(Dispatchers.Main) {
                _connectionStage.value = "正在完成相机配对，机身会重启 Wi‑Fi，随后自动重连"
            }
            delay(pairingSettleMs)
            if (connection !== c) throw IOException("配对等待期间会话已断开，请重新连接后再试")
            val sub = runCatching {
                operation(0x935a, intArrayOf(0x2001), expected = c, timeoutMs = 8_000L).response.code
            }.getOrElse { e ->
                DoukLog.e("NikonPtp", "PAIR_SUBMIT_FAIL", "error" to (e.message ?: ""))
                exitPairingMode(c)
                throw e
            }
            DoukLog.i("NikonPtp", "PAIR_SUBMIT", "code" to "0x%04X".format(sub))
            exitPairingMode(c)
            if (sub == 0x2001) {
                pairingDone = true
                _pairingRequired.value = false
                activeListener?.onLog("配对已完成，机身正在把服务切到正常模式；若没有自动连回来，点一次「重试」")
            }
            sub
        }
    }

    suspend fun beginPairing(version: Long): String {
        val c = sessionFor(version)
        // 原来只认「受限会话」才配对，结果相机在「连接至 PC」向导态但操作码表并未被裁到
        // 受限时，配对入口直接被挡死。改为按机身自己公布的能力判定：有 0x952B 就允许发。
        if (!c.restricted && !c.hostRegistration) throw IOException("相机未公布主机注册命令（0x952B），当前模式不支持配对")
        DoukLog.i("NikonPtp", "PAIR_MODE_ENTER", "code" to "0x%04X".format(enterPairingMode(c) ?: -1))
        val result = operation(0x952b, expected = c)
        if (result.response.code != 0x2001) throw CameraResponse(result.response.code)
        pairingPreparedAtMs = System.currentTimeMillis()
        return PtpIpWire.pairingCode(result.data)
    }
    suspend fun confirmPairing(version: Long) {
        val c = sessionFor(version)
        if (!c.restricted && !c.hostRegistration) throw IOException("配对会话状态已变化")
        // 机身要先落库主机档案再接受确认；确认发得太早会被回绝。等满 8.5s 窗口。
        val waited = System.currentTimeMillis() - pairingPreparedAtMs
        if (pairingPreparedAtMs > 0L && waited < pairingSettleMs) {
            withContext(Dispatchers.IO) { delay(pairingSettleMs - waited) }
        }
        val result = operation(0x935a, intArrayOf(0x2001), expected = c)
        if (result.response.code != 0x2001) throw CameraResponse(result.response.code)
        exitPairingMode(c)
        c.trace?.note("PAIR_SUBMIT_OK; waiting for user to finish wizard on camera; reconnect required")
    }

    // 用当前这条待配对会话直接请求 / 提交配对，不需要外部再传会话版本号
    suspend fun requestPairingNow(): String {
        val c = connection ?: throw IOException("会话已断开，请重新连接相机")
        if (!c.restricted && !c.hostRegistration) throw IOException("当前会话已是完整权限，不需要配对")
        DoukLog.i("NikonPtp", "PAIR_MODE_ENTER", "code" to "0x%04X".format(enterPairingMode(c) ?: -1))
        val result = operation(0x952b, expected = c)
        if (result.response.code != 0x2001) throw CameraResponse(result.response.code)
        pairingPreparedAtMs = System.currentTimeMillis()
        val code = PtpIpWire.pairingCode(result.data)
        DoukLog.i("NikonPtp", "PAIR_CODE", "code" to code)
        return code
    }

    suspend fun submitPairingNow(): Int {
        val c = connection ?: throw IOException("会话已断开，请重新连接相机")
        // 等满 8.5s 落库窗口再提交，避免机身还在写档案时把确认回绝。
        val waited = System.currentTimeMillis() - pairingPreparedAtMs
        if (pairingPreparedAtMs > 0L && waited < pairingSettleMs) {
            withContext(Dispatchers.IO) { kotlinx.coroutines.delay(pairingSettleMs - waited) }
        }
        val result = operation(0x935a, intArrayOf(0x2001), expected = c)
        DoukLog.i("NikonPtp", "PAIR_SUBMIT", "code" to "0x%04X".format(result.response.code))
        if (result.response.code == 0x2001) exitPairingMode(c)
        return result.response.code
    }

    fun clearPairingRequired() { _pairingRequired.value = false }
    suspend fun readCompression(version: Long): Long {
        val r = operation(0x1015, intArrayOf(0xd1bc), expected = sessionFor(version))
        if (r.response.code != 0x2001) throw CameraResponse(r.response.code)
        if (r.data.size != 1) throw IOException("压缩属性不是预期的单字节值")
        return r.data[0].toLong() and 0xff
    }
    suspend fun writeCompression(version: Long, value: Long): Boolean {
        require(value in 0..255)
        val r = operation(0x1016, intArrayOf(0xd1bc), byteArrayOf(value.toByte()), sessionFor(version))
        lastResponseCode = r.response.code
        return r.response.code == 0x2001
    }

    // ========== 🎛️ 相机属性 读取/设置/描述 (PTP 标准操作码) ==========
    // PTP 属性码常量表 (定义为顶层常量，避免 companion object 冲突)
                private val PROP_SHUTTER_SPEED: Short = 0x500D.toShort()
    private val PROP_FNUMBER: Short = 0x5007.toShort()
    private val PROP_ISO: Short = 0x500F.toShort()
    private val PROP_EXPOSURE_PROGRAM: Short = 0x500E.toShort()
    private val PROP_WHITE_BALANCE: Short = 0x5005.toShort()
    // 尼康专用属性码
                private val PROP_NIKON_AF_MODE: Short = 0xD161.toShort()  // AF-S / AF-C / MF

    /**
     * 📖 从相机读取指定属性的当前值 (GetDevicePropValue, OpCode 0x1015)
     * @return 属性值的原始字节数组, 无则 null
     */
    suspend fun getDevicePropValue(propCode: Short): ByteArray? =
        getDevicePropValue(propCode.toInt() and 0xFFFF)

    /**
     * 📖 从相机读取指定属性的当前值。
     *
     * `0x1D005`/`0x1D032` 这类 32 位属性走 `0x943B`，其余走标准 `0x1015`。
     * 不能把属性码先转 Short，否则高位会被截掉。
     */
    suspend fun getDevicePropValue(propCode: Int): ByteArray? = withContext(Dispatchers.IO) {
        if (!_isConnected.value) return@withContext null
        try {
            val opcode = NikonPropOpcode.read(propCode)
            val resp = sendOperation(opcode.toShort(), intArrayOf(NikonPropOpcode.param(propCode)),
                timeoutMs = PROP_QUERY_TIMEOUT_MS)
            if (resp != null && resp.isNotEmpty()) {
                return@withContext resp
            }
            return@withContext null
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) {
            Log.e(TAG, "读取属性失败: 0x${"%04X".format(propCode)}", e)
            return@withContext null
        }
    }

    /**
     * ⚙️ 向相机设置指定属性值 (SetDevicePropValue, OpCode 0x1016)
     * @param propCode 属性码 (如 0x500D=快门 0x5007=光圈)
     * @param valueBytes 要设置的值的字节表示
     * @return true=设置成功
     */
    suspend fun setDevicePropValue(propCode: Short, valueBytes: ByteArray): Boolean =
        setDevicePropValue(propCode.toInt() and 0xFFFF, valueBytes)

    /**
     * ⚙️ 向相机设置指定属性值。
     *
     * `0x1D0xx` 走 `0x943C`，其余走标准 `0x1016`；参数不再截断成 16 位。
     */
    suspend fun setDevicePropValue(propCode: Int, valueBytes: ByteArray): Boolean {
        if (!_isConnected.value) return false
        val opcode = NikonPropOpcode.write(propCode)
        val result = operation(opcode, intArrayOf(NikonPropOpcode.param(propCode)), valueBytes)
        lastResponseCode = result.response.code
        return result.response.code == 0x2001
    }

    /**
     * 便捷方法: 设置 UINT32 类型的属性值     */
    suspend fun setDevicePropValueUint32(propCode: Short, value: Int): Boolean {
        val buf = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(value)
        return setDevicePropValue(propCode, buf.array())
    }

    /**
     * 便捷方法: 设置 UINT16 类型的属性值     */
    suspend fun setDevicePropValueUint16(propCode: Short, value: Short): Boolean {
        val buf = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN)
        buf.putShort(value)
        return setDevicePropValue(propCode, buf.array())
    }

    /**
     * 便捷方法: 设置 UINT8 类型的属性值     */
    suspend fun setDevicePropValueUint8(propCode: Short, value: Byte): Boolean {
        return setDevicePropValue(propCode, byteArrayOf(value))
    }

    /**
     * 📋 获取属性描述 (GetDevicePropDesc, OpCode 0x1014)
     * 返回包含当前值、默认值、可选范围的原始字节数组
     */
    suspend fun getDevicePropDesc(propCode: Short): ByteArray? =
        getDevicePropDesc(propCode.toInt() and 0xFFFF)

    /**
     * 📋 获取属性描述。
     *
     * 属性码 > 0xFFFF 时走 `0x943A`；否则 `0x1014`。返回的仍然是同一套
     * `PropertyCode(2) / DataType(2) / GetSet(1) / Default / Current / Form` 布局。
     */
    suspend fun getDevicePropDesc(propCode: Int): ByteArray? = withContext(Dispatchers.IO) {
        if (!_isConnected.value) return@withContext null
        try {
            // 机身热点侧是单线程事务循环：连续几十条属性描述会把队列塞满，
            // 后面排队的控制命令跟着超时。每条之间留 40ms 让它收尾。
            delay(40)
            // 属性描述只给 8 秒：Z 6 Ⅱ 这类机身只公布 20 来个属性，剩下三十多条注定
            // 回 0x2006/0x200F。原来每条给 45 秒，一次连接同步就能把单线程命令队列堵满一分钟，
            // 图库和取景全排在后面超时。
            val opcode = NikonPropOpcode.desc(propCode)
            val resp = sendOperation(opcode.toShort(), intArrayOf(NikonPropOpcode.param(propCode)),
                timeoutMs = PROP_QUERY_TIMEOUT_MS)
            if (resp != null && resp.isNotEmpty()) {
                return@withContext resp
            }
            return@withContext null
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) {
            Log.e(TAG, "获取属性描述失败: 0x${"%04X".format(propCode)}", e)
            return@withContext null
        }
    }

    /** PTP 数据类型码与字节宽度 */
    private fun ptpTypeSize(dataType: Int): Int = when (dataType) {
        0x0001, 0x0002, 0xFFFF -> 1
        0x0003, 0x0004 -> 2
        0x0005, 0x0006 -> 4
        0x0007, 0x0008 -> 8
        else -> 4
    }

    private fun readLeRaw(bytes: ByteArray, offset: Int, size: Int): Long {
        if (offset < 0 || offset + size > bytes.size) return 0L
        var v = 0L
        for (i in 0 until size) {
            v = v or ((bytes[offset + i].toLong() and 0xFF) shl (8 * i))
        }
        return v
    }

    /**
     * 拉取并解析设备属性描述（含枚举可选值与当前值）。     * DevicePropertyDesc dataset 布局（小端、字节紧凑）：     * u16 code / u16 dataType / u8 getSet / factoryValue(size) / currentValue(size) / u8 formFlag
     * formFlag=2(枚举): u16 count + N×value(size)；formFlag=1(范围): min/max/step 各 size
     */
    suspend fun fetchPropDesc(propCode: Short): PropDesc? =
        fetchPropDesc(propCode.toInt() and 0xFFFF)

    suspend fun fetchPropDesc(propCode: Int): PropDesc? {
        val hex = "%04X".format(propCode)
        val bytes = try {
            getDevicePropDesc(propCode)
        } catch (e: Exception) {
            Log.w(TAG, "PROP_DESC_FAIL 0x$hex 响应=0x${"%04X".format(lastResponseCode)} msg=${e.message}")
            DoukLog.w("Prop", "DESC_FAIL", "prop" to "0x$hex", "code" to "0x%04X".format(lastResponseCode), "msg" to e.message)
            return null
        }
        if (bytes == null) {
            Log.w(TAG, "PROP_DESC_NULL 0x$hex 响应=0x${"%04X".format(lastResponseCode)}")
            DoukLog.w("Prop", "DESC_NULL", "prop" to "0x$hex", "code" to "0x%04X".format(lastResponseCode))
            return null
        }
        return try {
            val d = PtpIpWire.numericProperty(bytes)
            // 扩展描述（0x943A）的 PropertyCode 字段仍然只带低 16 位；只要低 16 位
            // 对得上就接受，避免把 0x1D005 误判成 0xD005 后整条描述被丢掉。
            val expectedLow = propCode and 0xFFFF
            if (d.code != expectedLow) {
                Log.w(TAG, "PROP_DESC_MISMATCH 0x$hex 实际=0x${"%04X".format(d.code)} len=${bytes.size}")
                DoukLog.w("Prop", "DESC_MISMATCH", "prop" to "0x$hex", "actual" to "0x%04X".format(d.code), "len" to bytes.size)
                return null
            }
            Log.i(TAG, "PROP_DESC OK 0x$hex type=0x${d.type.toString(16)} cur=${d.current} values=${d.values.size} writable=${d.writable}")
            DoukLog.d("Prop", "DESC_OK", "prop" to "0x$hex", "cur" to d.current, "values" to d.values.size, "writable" to d.writable)
            PropDesc(d.type, d.writable, d.current, d.values, d.min, d.max, d.step)
        } catch (e: java.io.IOException) {
            Log.w(TAG, "PROP_DESC_PARSE_FAIL 0x$hex len=${bytes.size} msg=${e.message}")
            DoukLog.w("Prop", "DESC_PARSE_FAIL", "prop" to "0x$hex", "len" to bytes.size,
                "msg" to e.message, "bytes" to bytes.joinToString("") { "%02X".format(it) })
            activeListener?.onLog("属性描述无效: ${e.message}")
            null
        }
    }

    /**
     * 0x5003 ImageSize 在 Z 系上是 PTP 字符串（如 "5568x3712"），不是数值数组。
     * 写入后按字符串回读校验，避免尼康回 OK 但机身没变。
     */
    suspend fun setImageSize(size: String): Boolean = withContext(Dispatchers.IO) {
        if (!_isConnected.value) return@withContext false
        lastWriteVerified = false
        val count = size.length
        val bytes = ByteArray(1 + count * 2 + 2)
        bytes[0] = count.toByte()
        for (i in 0 until count) {
            val c = size[i].code
            bytes[1 + i * 2] = (c and 0xFF).toByte()
            bytes[1 + i * 2 + 1] = ((c shr 8) and 0xFF).toByte()
        }
        withFramesPaused {
            var ok = false
            var verified = false
            for (attempt in 0 until 3) {
                try {
                    sendOperation(OP_NIKON_DEVICE_READY)
                    delay(if (attempt == 0) 60 else 120)
                    ok = setDevicePropValue(0x5003.toShort(), bytes)
                    if (ok) {
                        delay(if (attempt == 0) 140 else 220)
                        val readBack = runCatching { readPropAsString(0x5003) }.getOrNull()
                        verified = readBack == size
                        if (verified) break
                        DoukLog.w("Prop", "SET_IMAGE_SIZE_MISMATCH", "want" to size, "got" to (readBack ?: "null"))
                    } else if (lastResponseCode != 0x2019) break
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    break
                }
            }
            lastWriteVerified = verified
            DoukLog.i(
                "Prop", "SET_IMAGE_SIZE",
                "size" to size, "ok" to ok, "verified" to verified,
                "code" to "0x%04X".format(lastResponseCode)
            )
            ok && verified
        }
    }

    /**
     * 按相机枚举/范围的原生值下发属性（设置前先发尼康 DeviceReady 0x90C8）。
     * 写完后立刻用 GetDevicePropValue 回读：尼康在智能设备/取景受限状态下会先回 0x2001 OK、
     * 但实际不改机身值；只凭返回码判断会把「没生效」误报成「已写入」。这里只有回读一致才算成功。
     * @param dataType 由 fetchPropDesc 返回的 PTP 数据类型码
     */
    suspend fun setPropRawValue(propCode: Short, dataType: Int, rawValue: Long): Boolean =
        setPropRawValue(propCode.toInt() and 0xFFFF, dataType, rawValue)

    suspend fun setPropRawValue(propCode: Int, dataType: Int, rawValue: Long): Boolean = withContext(Dispatchers.IO) {
        if (!_isConnected.value) return@withContext false
        lastWriteVerified = false
        // 取景事务占着机身时写属性会被回 0x2019：先停取景，写完自动恢复监视
        withFramesPaused {
            val size = ptpTypeSize(dataType)
            val bytes = ByteArray(size)
            var v = rawValue
            for (i in 0 until size) { bytes[i] = (v and 0xFF).toByte(); v = v shr 8 }
            var ok = false
            var verified = false
            for (attempt in 0 until 3) {
                try {
                    sendOperation(OP_NIKON_DEVICE_READY)
                    delay(if (attempt == 0) 60 else 120)
                    ok = setDevicePropValue(propCode, bytes)
                    if (ok) {
                        // 关键：等机身把新值落到属性表后再回读，避免读到写前的缓存值
                        delay(if (attempt == 0) 140 else 220)
                        val readBack = runCatching { getDevicePropValue(propCode) }.getOrNull()
                        verified = readBack != null && readBack.size >= size &&
                            readBack.copyOf(size).contentEquals(bytes)
                        if (verified) break
                        DoukLog.w(
                            "Prop", "SET_READBACK_MISMATCH",
                            "prop" to "0x%04X".format(propCode),
                            "want" to bytes.joinToString("") { "%02X".format(it) },
                            "got" to (readBack?.copyOf(size)?.joinToString("") { "%02X".format(it) } ?: "null"),
                            "attempt" to attempt
                        )
                    } else if (lastResponseCode != 0x2019) {
                        break
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e(TAG, "下发属性原始值失败: 0x${"%04X".format(propCode)}", e)
                    break
                }
            }
            lastWriteVerified = verified
            DoukLog.i("Prop", "SET_RAW", "prop" to "0x%04X".format(propCode),
                "raw" to rawValue, "ok" to ok, "verified" to verified,
                "code" to "0x%04X".format(lastResponseCode))
            ok && verified
        }
    }

    suspend fun getPropRawValue(propCode: Short, dataType: Int): Long? =
        getPropRawValue(propCode.toInt() and 0xFFFF, dataType)

    /** 读取属性当前原始值（按给定数据类型宽度解析）；支持 >0xFFFF 的 Ex 属性。 */
    suspend fun getPropRawValue(propCode: Int, dataType: Int): Long? {
        val bytes = getDevicePropValue(propCode) ?: return null
        val size = ptpTypeSize(dataType).coerceAtMost(bytes.size)
        if (size <= 0) return null
        return readLeRaw(bytes, 0, size)
    }

    /** 读取曝光模式码 (0x500E): 1=手动M, 2=程序自动P, 3=光圈优先A, 4=快门优先S；null=读取失败 */
    suspend fun getExposureProgram(): Int? {
        val bytes = getDevicePropValue(PROP_EXPOSURE_PROGRAM) ?: return null
        if (bytes.isEmpty()) return null
        return (bytes[0].toInt() and 0xFF)
    }

    /**
     * 🔄 连接成功后同步相机当前参数值 (快门/光圈/ISO)
     * @return Map<propCode, rawValue> 
     */
    suspend fun syncAllDeviceProps(): Map<Short, Int> = withContext(Dispatchers.IO) {
        val result = mutableMapOf<Short, Int>()
        val propsToSync = listOf(PROP_SHUTTER_SPEED, PROP_FNUMBER, PROP_ISO)
        for (prop in propsToSync) {
            try {
                val bytes = getDevicePropValue(prop)
                if (bytes != null && bytes.size >= 4) {
                    val value = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getInt(0)
                    result[prop] = value
                    activeListener?.onLog("📖 读取灞炴€?0x${"%04X".format(prop.toInt() and 0xFFFF)} = $value")
                } else if (bytes != null && bytes.size >= 2) {
                    val value = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getShort(0).toInt() and 0xFFFF
                    result[prop] = value
                    activeListener?.onLog("📖 读取灞炴€?0x${"%04X".format(prop.toInt() and 0xFFFF)} = $value")
                }
            } catch (e: CancellationException) { throw e
        } catch (e: Exception) {
                Log.w(TAG, "同步属性: 0x${"%04X".format(prop.toInt() and 0xFFFF)} 失败: ${e.message}")
            }
        }
        return@withContext result
    }

    /**
     * 📸 [真实功能] 获取机身 SD 卡内的真实照片列表 (防爆内存分页拉取设计)
     */
    @Volatile var storageStatus: String = ""
        private set
    /** 本次窗口之后是否还有更早的照片：图库下拉续读靠它判断 */
    @Volatile var storageHasMore: Boolean = false
        private set
    /** 上一次枚举的完整结果：进图库复用，避免每次都把 400+ 个 0x1008 重读一遍（省电、省等待） */
    @Volatile private var storageCache: List<com.lutcamera.lutcamerapro.model.CameraStorageFile>? = null
    @Volatile private var storageCacheVersion: Long = -1L
    @Volatile private var storageCacheAt: Long = 0L
    /**
     * 【图库卡顿修复】句柄全表（0x1007 一次拿全，<100ms）+ 已读过 ObjectInfo 的句柄集合。
     * 翻页时：句柄表直接复用（不重发 0x1004/0x1007），只对窗口内「没读过 0x1008」的
     * 句柄补读 —— 旧逻辑每次翻页都从 start=0 全量重读，120 张 ≈ 8 秒串行事务，
     * 命令通道被独占，缩略图/控制全部排队，这就是「图库刚开始卡顿」的来源。
     */
    @Volatile private var storageHandleIndex: List<Int>? = null
    @Volatile private var storageInfoRead: Set<Int> = emptySet()
    fun invalidateStorageCache() {
        storageCache = null
        storageHandleIndex = null
        storageInfoRead = emptySet()
    }

    // ===== 优化校准（Picture Control）=====
    // 相机把自定义优化校准放在 9 个槽位里（C-1 ~ C-9）。Z 6 Ⅱ 公布的命令里就有：
    // 0x90CC GetPictCtrlData、0x90CD SetPictCtrlData、0x90CF GetPicCtrlCapability。
    // 数据体是机身私有结构，所以先做「读出来原样写回去」的克隆：长度和结构只要有一点不对，
    // 相机就会拒收（不会静默写坏），用它验证通道最安全。
    private val picCtrlLock = Mutex()

    /** 读一个槽位的优化校准原始数据体；槽位号 1..9 对应机内的 C-1..C-9。 */
    suspend fun readPicCtrlData(slot: Int): ByteArray? = withContext(Dispatchers.IO) {
        if (slot <= 0 || !_isConnected.value) return@withContext null
        picCtrlLock.withLock {
            // 真机（Z 50II / V1.11）实测：0x90CC 必须带两个参数，(itemCode, 0) 才收；
            // itemCode 1..9 是内置优化校准，0x0A/0x0B 也接受（疑似自定义槽），
            // 0x0C 起一律回 0x201D。第二参数固定 0。
            val candidates = if (slot in 1..11) {
                listOf(intArrayOf(slot, 0), intArrayOf(0x80 + slot, 0))
            } else {
                // 自定义槽 201..209 只认 itemCode 本身；0x80+201 会溢出成无效参数。
                listOf(intArrayOf(slot, 0))
            }
            for (args in candidates) {
                val attempt = runCatching { sendOperation(0x90CC.toShort(), args) }
                val argText = args.joinToString(",") { "0x%02X".format(it) }
                attempt.onFailure {
                    DoukLog.w("NikonPtp", "PICCTRL_READ_FAIL", "slot" to slot, "arg" to argText, "err" to errText(it))
                }
                if (attempt.isSuccess) {
                    DoukLog.i("NikonPtp", "PICCTRL_READ_OK", "slot" to slot, "arg" to argText, "len" to (attempt.getOrNull()?.size ?: 0))
                    return@withLock attempt.getOrNull()
                }
            }
            null
        }
    }

    private fun errText(t: Throwable): String = t.message?.take(120) ?: t::class.simpleName.orEmpty()

    /** 读该槽位的参数取值范围（对比度/饱和度等各维度的上下限）。 */
    suspend fun readPicCtrlCapability(slot: Int): ByteArray? = withContext(Dispatchers.IO) {
        if (slot <= 0 || !_isConnected.value) return@withContext null
        picCtrlLock.withLock {
            runCatching { sendOperation(0x90CF.toShort(), intArrayOf(slot)) }.getOrNull()
        }
    }

    /** 能力门控：命令集为空（老机型/被裁剪的 GetDeviceInfo）时保留“先试一次”的旧行为。 */
    fun supportsPicCtrlRead(): Boolean {
        val ops = connection?.operations ?: return true
        if (ops.isEmpty()) return true
        return 0x90CC in ops || 0x9443 in ops
    }

    fun supportsPicCtrlWrite(): Boolean {
        val ops = connection?.operations ?: return true
        if (ops.isEmpty()) return true
        return 0x90CD in ops
    }

    fun supportsPicCtrlReplace(): Boolean {
        val ops = connection?.operations ?: return true
        if (ops.isEmpty()) return true
        return 0x90CE in ops
    }

    /**
     * 覆盖已有槽位前的前置命令（0x90CE）。文档只给出“覆盖前发”的语义，参数形态未真机确认，
     * 所以先试 (slot, 0)，再回退单参数 slot；只有 0x2001 才算成功，其它都交给调用方决定是否继续。
     */
    suspend fun replacePicCtrlSlot(slot: Int): Int = withContext(Dispatchers.IO) {
        if (slot <= 0 || !_isConnected.value) return@withContext -1
        picCtrlLock.withLock {
            val attempts = listOf(intArrayOf(slot, 0), intArrayOf(slot))
            var last = -1
            for (args in attempts) {
                val code = runCatching {
                    operation(0x90CE, args, timeoutMs = 8_000L).response.code
                }.getOrDefault(-1)
                DoukLog.i(
                    "NikonPtp", "PICCTRL_REPLACE",
                    "slot" to slot, "argc" to args.size, "code" to "0x%04X".format(code)
                )
                if (code == 0x2001) return@withLock code
                last = code
                if (code != 0x201D && code != 0x2019) return@withLock code
            }
            last
        }
    }

    /** 读当前拍摄/视频优化校准（0xD200 / 0xD237）；用于写完回读确认。 */
    suspend fun readActivePictureControl(video: Boolean = false): Int? = withContext(Dispatchers.IO) {
        if (!_isConnected.value) return@withContext null
        val prop = if (video) 0xD237 else 0xD200
        val data = runCatching { getDevicePropValue(prop) }.getOrNull() ?: return@withContext null
        if (data.size >= 2) {
            val le = (data[0].toInt() and 0xFF) or ((data[1].toInt() and 0xFF) shl 8)
            if (le in 200..209 || le in 0..9) return@withContext le
        }
        if (data.size >= 4) {
            val le = (data[0].toInt() and 0xFF) or ((data[1].toInt() and 0xFF) shl 8) or
                ((data[2].toInt() and 0xFF) shl 16) or ((data[3].toInt() and 0xFF) shl 24)
            if (le in 200..209 || le in 0..9) return@withContext le
        }
        if (data.size == 1) return@withContext (data[0].toInt() and 0xFF)
        null
    }


    /** 诊断用：原样读某个设备属性的完整描述符（0x1014 GetDevicePropDesc）。 */
    suspend fun dumpDeviceProp(propCode: Int): ByteArray? = withContext(Dispatchers.IO) {
        if (!_isConnected.value) return@withContext null
        picCtrlLock.withLock {
            runCatching { sendOperation(0x1014.toShort(), intArrayOf(propCode)) }.getOrNull()
        }
    }

    /**
     * 诊断用：把 0x90CC 的 itemCode 从 1 扫到 64，记录每个 code 的响应码与数据长度，
     * 用来找出「机内 9 个内置优化校准之外」的自定义槽编码。
     */
    suspend fun probePicCtrlItems(): List<String> = withContext(Dispatchers.IO) {
        if (!_isConnected.value) return@withContext emptyList()
        picCtrlLock.withLock {
            val out = mutableListOf<String>()
            for (item in 1..64) {
                val code = runCatching {
                    val r = operation(0x90CC, intArrayOf(item, 0), timeoutMs = 4_000L)
                    r.response.code to (r.data?.size ?: 0)
                }.getOrNull() ?: (-1 to 0)
                out += "item=0x%02X code=0x%04X len=%d".format(item, code.first, code.second)
            }
            DoukLog.i("NikonPtp", "PICCTRL_PROBE", "lines" to out.joinToString(" | "))
            out
        }
    }


    /** 把一份优化校准数据写进指定槽位。返回相机响应码，0x2001 为成功。 */
    suspend fun writePicCtrlData(slot: Int, data: ByteArray): Int = withContext(Dispatchers.IO) {
        if (slot <= 0 || !_isConnected.value) return@withContext -1
        picCtrlLock.withLock {
            // Z 50II 实测：0x90CD 必须是 (itemCode, 1)，第二参数固定 1（读那边是 0）。
            // 其余取值一律 0x201D，所以这里按 1 优先，其余作为回退记录用。
            val attempts = listOf(intArrayOf(slot, 1), intArrayOf(slot, 0), intArrayOf(slot, data.size))
            var last = -1
            for (args in attempts) {
                val code = runCatching {
                    operation(0x90CD, args, data, timeoutMs = 12_000L).response.code
                }.getOrDefault(-1)
                DoukLog.i("NikonPtp", "PICCTRL_WRITE", "slot" to slot, "arg2" to args[1], "code" to "0x%04X".format(code), "size" to data.size)
                if (code == 0x2001) return@withLock code
                last = code
                // 只有“参数形态不接受”才值得换下一组；0x201D = InvalidDevicePropValue/参数错误。
                if (code != 0x201D && code != 0x2019) return@withLock code
            }
            last
        }
    }

    /** 把某个自定义槽设为机身当前使用的优化校准（0xD200 ActivePicCtrlItem，C-1..C-9 = 201..209）。 */
    suspend fun setActivePictureControl(profileId: Int): Boolean = withContext(Dispatchers.IO) {
        if (!_isConnected.value) return@withContext false
        val ok = setDevicePropValueUint16(0xD200.toShort(), profileId.toShort())
        DoukLog.i("NikonPtp", "PICCTRL_ACTIVE", "profile" to profileId, "ok" to ok)
        ok
    }

    /**
     * 删除一个自定义优化校准槽（0x90CE，一个参数）。
     * 真机上删除是破坏性操作：槽里的配方会消失，App 侧写前会先备份。
     */
    suspend fun deletePicCtrlData(slot: Int): Int = withContext(Dispatchers.IO) {
        if (slot <= 0 || !_isConnected.value) return@withContext -1
        picCtrlLock.withLock {
            val code = runCatching {
                operation(0x90CE, intArrayOf(slot), timeoutMs = 8_000L).response.code
            }.getOrDefault(-1)
            DoukLog.i("NikonPtp", "PICCTRL_DELETE", "slot" to slot, "code" to "0x%04X".format(code))
            code
        }
    }

    /**
     * 按单个句柄补一条图库条目。
     * 相机新拍的照片走事件（0xC101 / 0x4002）通知，句柄不会出现在 GetObjectHandles 的结果里，
     * 只能按句柄单独取一次 GetObjectInfo。解析口径与 fetchCameraPhotos 保持一致。
     */
    suspend fun readStorageFileByHandle(handle: Int): com.lutcamera.lutcamerapro.model.CameraStorageFile? =
        withContext(Dispatchers.IO) {
            if (handle == 0 || !_isConnected.value || connection == null) return@withContext null
            // 图库正在枚举时别插命令：尼康在枚举期间收到别的命令会直接取消事务（0x201F）
            var waited = 0
            while (storageBusy && _isConnected.value && waited < 20) {
                delay(300); waited++
            }
            val packet = runCatching { sendOperation(0x1008.toShort(), intArrayOf(handle)) }.getOrNull()
                ?: return@withContext null
            if (packet.size < 53) return@withContext null
            val buf = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN)
            val format = buf.getShort(4)
            // 0x3001 = Association（文件夹），不是照片
            if (format == 0x3001.toShort()) return@withContext null
            val compressedSize = buf.getInt(8).toLong().coerceAtLeast(1024L)
            val protection = buf.getShort(6).toInt() and 0xFFFF
            val isRaw = format == 0xB101.toShort() || format == 0xB103.toShort()
            var fileName = "DSC_${handle}.JPG"
            var captureMillis: Long? = null
            runCatching {
                val strLen = packet[52].toInt() and 0xFF
                if (strLen > 0 && 53 + strLen * 2 <= packet.size) {
                    fileName = String(packet, 53, (strLen - 1) * 2, Charsets.UTF_16LE)
                    captureMillis = parsePtpStringTime(packet, 53 + strLen * 2)
                }
            }
            com.lutcamera.lutcamerapro.model.CameraStorageFile(
                handle = handle,
                fileName = fileName,
                sizeBytes = compressedSize,
                dateModified = captureMillis ?: System.currentTimeMillis(),
                isRaw = isRaw,
                folder = null,
                isLocked = protection != 0
            ).also { file ->
                // 会话缓存前插一条：否则下次进图库命中的是旧列表，新照片又「消失」了。
                storageCache = storageCache?.let { cache ->
                    if (cache.any { it.handle == handle }) cache
                    else listOf(file) + cache.filter { it.handle != handle }
                }
                // 【卡顿修复】新拍照片同步进句柄索引 + 已读集合：
                // 翻页复用句柄表时它才会出现在窗口里，且不会被再发一次 0x1008。
                if (storageHandleIndex != null && handle !in storageHandleIndex!!) {
                    storageHandleIndex = listOf(handle) + storageHandleIndex!!
                }
                storageInfoRead = storageInfoRead + handle
            }
        }
    suspend fun fetchCameraPhotos(startIdx: Int = 0, count: Int = 50, prepareTransfer: Boolean = false,
        force: Boolean = false, quiet: Boolean = false): List<com.lutcamera.lutcamerapro.model.CameraStorageFile> = withContext(Dispatchers.IO) {
        storageStatus = "正在读取相机文件列表"
        val resultList = mutableListOf<com.lutcamera.lutcamerapro.model.CameraStorageFile>()
        val storageConnection = connection ?: return@withContext resultList
        val socket = storageConnection.command
        if (socket.isClosed || !_isConnected.value) return@withContext resultList

        // 【卡顿修复】句柄全表 + 已读 ObjectInfo 都在缓存里时，翻页不再从 0 重扫：
        // 0x1004/0x1007 枚举句柄很便宜（<100ms），贵的是逐张 0x1008（每张 ~70ms 串行）。
        // 旧逻辑每次翻页都 start=0 全量重读，120 张要 8 秒+，命令通道被独占，
        // 缩略图/控制全部排队 —— 这就是「图库刚开始卡顿」的直接来源。
        val cached = storageCache
        val cachedHandles = storageHandleIndex
        if (!force && cached != null && cachedHandles != null &&
            storageCacheVersion == sessionVersion && storageCacheAt > 0L &&
            SystemClock.elapsedRealtime() - storageCacheAt < 15 * 60_000L) {
            // 窗口内的句柄全部读过 ObjectInfo：直接切窗口返回，一条 PTP 命令都不发。
            val validStart = minOf(startIdx, cachedHandles.size)
            val endIdx = minOf(validStart + count, cachedHandles.size)
            val windowRead = cachedHandles.subList(validStart, endIdx).all { it in storageInfoRead }
            if (windowRead) {
                storageStatus = "已复用本次会话的机身列表（${cached.size} 张）"
                storageHasMore = endIdx < cachedHandles.size
                DoukLog.i("Storage", "CACHE_HIT", "photos" to cached.size,
                    "window" to "[$validStart - $endIdx]",
                    "ageMs" to SystemClock.elapsedRealtime() - storageCacheAt)
                return@withContext cached.filter { file ->
                    // 缓存按句柄倒序存，直接按窗口句柄取
                    file.handle in cachedHandles.subList(validStart, endIdx).toSet()
                }
            }
        }

        val wasLiveView = _isLiveViewActive.value
        DoukLog.i("Storage", "ENUM_BEGIN", "liveView" to wasLiveView, "prepareTransfer" to prepareTransfer,
            "start" to startIdx, "count" to count)
        try {
            storageBusy = true
            // Drain the current transaction before transferring files.
            if (wasLiveView) {
                stopForStorage(storageConnection)
            }
            if (prepareTransfer) {
                // 【日志实证修复】彻底停发 0x9010 AdvancedTransfer：
                // Z 6_Ⅱ (V1.70) 对这条长时间不响应；客户端超时放弃后，机身迟到的响应
                // 字节留在 socket 里，被下一条命令当自己的响应读走 —— PTP/IP 命令流
                // 从此错位，之后所有命令快速失败（图库读不出、二次进监视黑屏，12:19 会话
                // 完整复现）。枚举本身只靠 0x1004/0x1007 就能完成（两次预读日志实证），
                // 相册通道同样不发这条。任何机身都不再发。
                val profile = storageConnection.protocol
                DoukLog.i("Storage", "ADVANCED_TRANSFER_SKIPPED", "reason" to "desync risk",
                    "profile" to profile.id, "policy" to profile.transfer.name)
                if (profile.transfer == TransferPolicy.SKIP_NO_PARAM) {
                    activeListener?.onLog("${profile.label} 上无参数 AdvancedTransfer 会被拒，跳过这一条直接读列表")
                }
            }

            // 【卡顿修复】同一会话内句柄全表直接复用：0x1004/0x1007 只在第一次进图库时
            // 发一次（实测 <100ms），翻页/二次进图库不再重扫全表，只补读窗口内还没
            // 读过 ObjectInfo 的句柄。force（用户主动刷新 / 锁定导入全表扫）时仍重新枚举。
            var denied = 0
            var hasMore = false

            suspend fun infoOf(handle: Int): ByteArray? = try {
                sendOperation(0x1008.toShort(), intArrayOf(handle))
            } catch (e: CameraResponse) {
                if (e.code == 0x200f) denied++
                DoukLog.w("Storage", "OBJECT_INFO_FAIL", "handle" to handle,
                    "code" to "0x%04X".format(e.code))
                null
            }

            val reuseHandles = if (force) null else storageHandleIndex?.takeIf {
                storageCacheVersion == sessionVersion && it.isNotEmpty()
            }
            val folderOf = HashMap<Int, String>()
            val dirs = ArrayList<Pair<Int, String>>()
            val ordered: List<Int>
            if (reuseHandles != null) {
                ordered = reuseHandles
                DoukLog.i("Storage", "HANDLE_INDEX_REUSE", "handles" to ordered.size,
                    "infoRead" to storageInfoRead.size)
            } else {
            // 1/2. 枚举机身对象句柄：先取存储 ID，再按存储发 GetObjectHandles。
            //      直接拿 0xFFFFFFFF 当 storageID，尼康这边会判非法句柄，回 0xA002（私有码）或 0x201F（事务取消）。
            suspend fun readStorageIds(
                opcode: Int,
                label: String,
                mergeAllRounds: Boolean = false
            ): List<Int> {
                // 0x1004/0x9209 的返回都是「数量 + 各存储 ID」，parseU32Array 会剥掉首项。
                // 事务被取消（0x201F）常常是上一条命令的数据没读干净，重发一次即可清掉。
                var ids: List<Int> = emptyList()
                for (attempt in 0 until 3) {
                    try {
                        val raw = sendOperation(opcode.toShort(), intArrayOf())
                        val parsed = parseU32Array(raw)
                        ids = (ids + parsed).distinct()
                        DoukLog.i("Storage", "STORAGE_IDS_RAW", "source" to label,
                            "attempt" to attempt + 1,
                            "bytes" to (raw?.size ?: 0),
                            "hex" to (raw?.take(16)?.joinToString(" ") { "%02x".format(it) } ?: "-"),
                            "ids" to parsed.joinToString(","))
                        // 标准 0x1004 一次给全就停；0x9209 按 ImagingConsole xz 的做法
                        // 最多合并 3 轮，避免机身分多轮只吐出一个卡槽。
                        if (ids.isNotEmpty() && !mergeAllRounds) return ids
                    } catch (e: CameraResponse) {
                        DoukLog.w("Storage", "STORAGE_IDS_FAIL", "source" to label,
                            "attempt" to attempt + 1, "code" to "0x%04X".format(e.code))
                    } catch (e: Exception) {
                        DoukLog.w("Storage", "STORAGE_IDS_FAIL", "source" to label,
                            "attempt" to attempt + 1,
                            "error" to (e.message ?: e::class.java.simpleName))
                    }
                    delay(350)
                }
                return ids
            }

            var storageIds = readStorageIds(0x1004, "standard")
            if (storageIds.isEmpty() && 0x9209 in storageConnection.operations) {
                // 参考 ImagingConsole 的 GetVendorStorageIDs(0x9209)：只在标准 0x1004
                // 拿不到 StorageID 时兜底，避免改变 Z6II 已实证可用的标准路径。
                storageIds = readStorageIds(0x9209, "vendor", mergeAllRounds = true)
            }
            DoukLog.i("Storage", "STORAGE_IDS", "ids" to storageIds.joinToString(","))
            if (storageIds.isEmpty()) {
                DoukLog.w("Storage", "STORAGE_IDS_EMPTY",
                    "action" to "skip directory fallback", "fastHandles" to "will still try")
            }
            // 空 StorageID 不再盲发 -1：参考 ImagingConsole「no StorageID available」直接
            // 返回空图库；全存储快路径仍会先试，只有它也失败时才真正返回空列表。
            // 尼康无线会话里的 0x1007 一般只回「存储上的一个关联句柄」，
            // 真正的照片在它下面的文件夹（DCIM/100NCZ…）里，必须按关联句柄逐层展开。
            val storageList = storageIds

            suspend fun listHandles(sid: Int, association: Int): List<Int> = try {
                val packet = sendOperation(0x1007.toShort(), intArrayOf(sid, 0, association))
                val handles = parseU32Array(packet)
                DoukLog.i("Storage", "OBJECT_HANDLES", "sid" to sid, "allHandle" to association,
                    "count" to handles.size, "bytes" to (packet?.size ?: 0))
                handles
            } catch (e: Exception) {
                val code = (e as? CameraResponse)?.code
                DoukLog.w("Storage", "OBJECT_HANDLES_FAIL", "sid" to sid, "allHandle" to association,
                    "code" to (code?.let { "0x%04X".format(it) } ?: e.message ?: "?"))
                if (code == 0x2019 || code == 0xA002 || code == 0x201F) {
                    runCatching { stopForStorage(storageConnection) }
                    delay(350)
                }
                emptyList()
            }

            // —— 与同类实现「一次取全部存储句柄」同一策略：
            // 先直接请求「全部存储 / 全部格式」的句柄。机身认这一条就能一次拿完，
            // 不必再逐目录 0x1007/0x1008 下钻。Z 6 Ⅱ 上那几十条目录探测正是连接后
            // 命令队列被塞满、图库与取景跟着一起超时的主要来源。
            val fastHandles: List<Int> = if (!storageConnection.protocol.fastStorageHandles) {
                DoukLog.i("Storage", "FAST_HANDLES_SKIPPED", "profile" to storageConnection.protocol.id,
                    "reason" to "profile disallows all-storage handles")
                emptyList()
            } else try {
                val packet = sendOperation(0x1007.toShort(), intArrayOf(-1, 0, 0))
                parseU32Array(packet).also {
                    DoukLog.i("Storage", "FAST_HANDLES", "count" to it.size, "bytes" to (packet?.size ?: 0))
                }
            } catch (e: Exception) {
                val code = (e as? CameraResponse)?.code
                DoukLog.w("Storage", "FAST_HANDLES_FAIL",
                    "code" to (code?.let { "0x%04X".format(it) } ?: (e.message ?: "?")))
                if (code == 0x2019 || code == 0xA002 || code == 0x201F) {
                    runCatching { stopForStorage(storageConnection) }
                    delay(350)
                }
                emptyList()
            }

            // 参考 ImagingConsole：全存储 0x1007 拿不到句柄时，现代 Z 还可以走
            // 0x9434 GetObjectsMetaData。只在快路径失败后启用，正常 Z6II 的
            // 0x1007(-1,0,0) 路径完全不受影响。
            val metadataHandles: List<Int> = if (
                fastHandles.isEmpty() && storageIds.isNotEmpty() &&
                supportsModernMetadata(storageConnection)
            ) {
                val merged = ArrayList<Int>()
                for (sid in storageIds) {
                    try {
                        val packet = sendOperation(
                            0x9434.toShort(), intArrayOf(sid, 0, 0), timeoutMs = 15_000L
                        )
                        val handles = NikonObjectsMetadataParser.handles(packet)
                        DoukLog.i("Storage", "OBJECTS_METADATA", "sid" to sid,
                            "count" to handles.size, "bytes" to (packet?.size ?: 0))
                        merged.addAll(handles)
                    } catch (e: Exception) {
                        val code = (e as? CameraResponse)?.code
                        DoukLog.w("Storage", "OBJECTS_METADATA_FAIL", "sid" to sid,
                            "code" to (code?.let { "0x%04X".format(it) } ?: (e.message ?: "?")))
                        if (code == 0x2019 || code == 0xA002 || code == 0x201F) {
                            runCatching { stopForStorage(storageConnection) }
                            delay(350)
                        }
                    }
                }
                merged.distinct()
            } else {
                emptyList()
            }

            val rootFiles = ArrayList<Int>()
            val visited = HashSet<Int>()
            val candidates = ArrayList<Pair<Int, String>>()

            suspend fun walk(handles: List<Int>, fallbackName: String?, depth: Int) {
                if (handles.isEmpty() || depth > 3) return
                // 内存卡是「DCIM / 100NIKON / 照片」这种一层一个类型：同一层要么全是文件夹，
                // 要么全是照片。只探首个条目判断这一层的类型，就既不会把文件夹当照片、
                // 漏掉里面的照片，也不会对上千张照片逐条发 0x1008 把机身队列塞满。
                val first = handles.firstOrNull() ?: return
                val firstPacket = infoOf(first)
                val firstIsDir = firstPacket != null && firstPacket.size >= 6 &&
                    ByteBuffer.wrap(firstPacket).order(ByteOrder.LITTLE_ENDIAN).getShort(4) == 0x3001.toShort()
                if (!firstIsDir) {
                    rootFiles.addAll(handles)
                    return
                }
                for (h in handles) {
                    if (!visited.add(h)) continue
                    val packet = if (h == first) firstPacket else infoOf(h)
                    if (packet == null || packet.size < 53) continue
                    val fmt = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN).getShort(4)
                    if (fmt != 0x3001.toShort()) {
                        rootFiles.add(h)
                        continue
                    }
                    val dirName = runCatching {
                        val strLen = packet[52].toInt() and 0xFF
                        if (strLen > 0 && 53 + strLen * 2 <= packet.size)
                            String(packet, 53, (strLen - 1) * 2, Charsets.UTF_16LE).trim()
                        else ""
                    }.getOrNull()?.takeIf { it.isNotBlank() } ?: fallbackName ?: "机身存储"
                    DoukLog.i("Storage", "FOLDER_OPEN", "handle" to h, "depth" to depth, "dir" to dirName)
                    dirs.add(h to dirName)
                    val children = ArrayList<Int>()
                    for (sid in storageList) children.addAll(listHandles(sid, h))
                    walk(children, dirName, depth + 1)
                }
            }

            if (fastHandles.isNotEmpty()) {
                // 一次拿全：不再走目录树，也不再对每层重复发 0x1007
                fastHandles.forEach { candidates.add(it to "机身存储") }
            } else if (metadataHandles.isNotEmpty()) {
                // 0x9434 元数据兜底：只给句柄，文件名/日期仍由窗口内的 0x1008 校验补齐
                metadataHandles.forEach { candidates.add(it to "机身存储") }
                DoukLog.i("Storage", "OBJECTS_METADATA_USED", "count" to metadataHandles.size)
            } else {
                // 机身不认「全部存储」时，退回逐目录分层探测
                val rootHandles = ArrayList<Int>()
                for (sid in storageList) {
                    for (parent in intArrayOf(-1, 0)) {
                        val top = listHandles(sid, parent)
                        if (top.isNotEmpty()) {
                            top.forEach { rootHandles.add(it) }
                            break
                        }
                    }
                }
                walk(rootHandles, null, 0)
                // 每个目录再单独取一次子句柄（这一步很便宜，0x1007 只回句柄列表），
                // 这样不同文件夹里的照片都会进同一个候选池。
                dirs.forEach { (handle, name) ->
                    for (sid in storageList) {
                        listHandles(sid, handle).forEach { child -> candidates.add(child to name) }
                    }
                }
                rootFiles.forEach { candidates.add(it to "机身存储") }
            }
            candidates.forEach { (h, name) -> if (folderOf[h] == null) folderOf[h] = name }
            // 机身的 ObjectHandle 是递增分配的，倒序就是最新在前；跨文件夹统一按句柄排序
            ordered = candidates.map { it.first }.distinct().sortedDescending()
            // 句柄全表存进会话缓存：翻页/二次进图库直接复用，不再重发 0x1004/0x1007
            storageHandleIndex = ordered
            } // else（重新枚举）结束

            val total = ordered.size
            val validStart = minOf(startIdx, total)
            val endIdx = minOf(validStart + count, total)
            hasMore = endIdx < total

            // 【卡顿修复】窗口内已读过 ObjectInfo 的句柄直接从缓存取，只对新增句柄发 0x1008。
            // 翻页时窗口 [0,120) 已读过，新窗口 [0,180) 只需补读 [120,180) 的 60 张，
            // 而不是旧逻辑那样 180 张全部重读。
            val infoCache = HashMap<Int, com.lutcamera.lutcamerapro.model.CameraStorageFile>()
            if (reuseHandles != null) {
                storageCache?.forEach { f -> if (f.handle !in infoCache) infoCache[f.handle] = f }
            }
            val readSoFar = HashSet(storageInfoRead)
            var infoCount = 0
            ordered.subList(validStart, endIdx).forEach { handle ->
                if (reuseHandles != null && handle in infoCache) {
                    resultList.add(infoCache.getValue(handle))
                    return@forEach
                }
                // 每 8 张歇 60ms：机身热点侧一次只处理一条事务，全速连发反而让整页更慢，
                // 还会把后续控制命令挤到超时。
                if (++infoCount % 8 == 0) delay(60)
                val infoPacket = infoOf(handle) ?: return@forEach
                readSoFar.add(handle)
                if (infoPacket.size < 53) return@forEach
                val infoBuf = ByteBuffer.wrap(infoPacket).order(ByteOrder.LITTLE_ENDIAN)
                val compressedSize = infoBuf.getInt(8)
                val format = infoBuf.getShort(4)
                if (format == 0x3001.toShort()) return@forEach
                val protection = infoBuf.getShort(6).toInt() and 0xFFFF
                val isRaw = format == 0xB101.toShort() || format == 0xB103.toShort()
                var fileName = "DSC_${handle}.JPG"
                var captureMillis: Long? = null
                runCatching {
                    val strLen = infoPacket[52].toInt() and 0xFF
                    if (strLen > 0 && 53 + strLen * 2 <= infoPacket.size) {
                        fileName = String(infoPacket, 53, (strLen - 1) * 2, Charsets.UTF_16LE)
                        captureMillis = parsePtpStringTime(infoPacket, 53 + strLen * 2)
                    }
                }.onFailure { if (isRaw) fileName = "DSC_${handle}.RAW" }
                if (captureMillis == null) {
                    DoukLog.w("Storage", "CAPTURE_DATE_MISS", "handle" to handle, "file" to fileName,
                        "len" to infoPacket.size)
                }
                resultList.add(
                    com.lutcamera.lutcamerapro.model.CameraStorageFile(
                        handle = handle,
                        fileName = fileName,
                        sizeBytes = compressedSize.toLong().coerceAtLeast(1024L),
                        dateModified = captureMillis ?: System.currentTimeMillis(),
                        isRaw = isRaw,
                        folder = folderOf[handle],
                        isLocked = protection != 0
                    )
                )
            }
            storageHasMore = hasMore
            // 【卡顿修复】把「已读 ObjectInfo 的条目」合并进会话缓存并刷新时间戳：
            // 旧代码这里从不写缓存，CACHE_HIT 永远不命中，每次翻页都全量重扫。
            // 新拍照片（拍照事件回调 readStorageFileByHandle 前插）也一并保留。
            if (resultList.isNotEmpty() || storageCache != null) {
                val merged = LinkedHashMap<Int, com.lutcamera.lutcamerapro.model.CameraStorageFile>()
                storageCache?.forEach { f -> if (f.handle !in merged) merged[f.handle] = f }
                resultList.forEach { f -> merged[f.handle] = f }
                // 按句柄倒序（最新在前），与 ordered 的顺序口径一致
                storageCache = merged.values.sortedByDescending { it.handle }
                storageInfoRead = readSoFar
                storageCacheVersion = sessionVersion
                storageCacheAt = SystemClock.elapsedRealtime()
                DoukLog.i("Storage", "CACHE_WRITE", "entries" to storageCache!!.size,
                    "infoRead" to readSoFar.size)
            }

            DoukLog.i("Storage", "ENUM_DONE", "folders" to dirs.size,
                "candidates" to total, "photos" to resultList.size,
                "denied" to denied, "hasMore" to hasMore)
            if (resultList.isNotEmpty()) {
                activeListener?.onLog(
                    "📂 已读到机身 ${dirs.size} 个目录 / 最新 ${total} 个文件，返回区间 [$validStart - $endIdx]" +
                        if (hasMore) "，更早的照片下拉再读" else ""
                )
            }

        } catch (e: CancellationException) { throw e
        } catch (e: Exception) {
            storageStatus = "读取失败：${e.message}"
            activeListener?.onLog("读取照片列表失败: ${e.message}")
        } finally {
            storageBusy = false
            if (wasLiveView && _isConnected.value && connection === storageConnection) startLiveView()
        }
        if (resultList.isNotEmpty()) {
            storageStatus = "已读取 ${resultList.size} 个文件" + if (storageHasMore) "，下拉继续加载更早的照片" else ""
        } else if (storageStatus == "正在读取相机文件列表" || storageStatus == "正在启动尼康传输流程") {
            storageStatus = "相机未返回可显示的文件"
        }
        return@withContext resultList
    }

    /**
     * 📸 [真实功能] 从机身拉取全尺寸原图字节流 (GetObject)
     */
    suspend fun downloadCameraPhoto(
        handle: Int,
        onProgress: ((copied: Long, total: Long) -> Unit)? = null
    ): ByteArray? = withContext(Dispatchers.IO) {
        val storageConnection = connection ?: return@withContext null
        val socket = storageConnection.command
        if (socket.isClosed || !_isConnected.value) return@withContext null

        val wasLiveView = _isLiveViewActive.value
        try {
            if (wasLiveView) {
                stopForStorage(storageConnection)
            }
            beginWifiBoost("原图传输")
            appContext?.let {
                DoukBleKeepAliveService.holdBriefWakeLock(it, 120_000L, "PTP 原图传输")
            }

            activeListener?.onLog("📥 正在通过 PTP 高速通道拉取原图 (Handle: $handle)...")

            // PTP 每个数据包通常 1MB 以上；按 180ms / 256KB 节流，避免传输时
            // 每包都去改 Compose 状态，同时保证界面上的速度是实时更新的。
            var lastCopied = -1L
            var lastAt = 0L
            val progress: ((Long, Long) -> Unit)? = onProgress?.let { sink ->
                { copied, total ->
                    val now = System.nanoTime()
                    if (copied != lastCopied &&
                        (lastAt == 0L || now - lastAt >= 180_000_000L || copied - lastCopied >= 256L * 1024L ||
                            (total > 0L && copied >= total))
                    ) {
                        lastCopied = copied
                        lastAt = now
                        sink(copied, total)
                    }
                }
            }

            // 1. 发送 GetObject (0x1009)
                val photoBytes = sendOperation(0x1009.toShort(), intArrayOf(handle), progress)



            
            return@withContext photoBytes
        } catch (e: CancellationException) { throw e
        } catch (e: Exception) {
            activeListener?.onLog("下载照片失败: ${e.message}")
            return@withContext null
        } finally {
            endWifiBoost("原图传输")
            if (wasLiveView && _isConnected.value && connection === storageConnection) startLiveView()
        }
    }

    /**
     * 📹 视频原文件流式拉取：GetObject 的数据包直接写进 [sink]，
     * 不经过 ByteArray，避免 1–4 GB 的 MOV 直接把进程内存打爆。
     */
    suspend fun downloadCameraPhotoToFile(
        handle: Int,
        sink: java.io.OutputStream,
        onProgress: ((copied: Long, total: Long) -> Unit)? = null
    ): Boolean = withContext(Dispatchers.IO) {
        val storageConnection = connection ?: return@withContext false
        val socket = storageConnection.command
        if (socket.isClosed || !_isConnected.value) return@withContext false
        val wasLiveView = _isLiveViewActive.value
        try {
            if (wasLiveView) stopForStorage(storageConnection)
            beginWifiBoost("视频传输")
            appContext?.let {
                DoukBleKeepAliveService.holdBriefWakeLock(it, 120_000L, "PTP 视频传输")
            }
            activeListener?.onLog("📥 正在流式拉取视频 (Handle: $handle)…")
            val result = operation(
                0x1009, intArrayOf(handle), expected = storageConnection,
                onDataProgress = onProgress, timeoutMs = 600_000L, dataSink = sink
            )
            if (result.response.code != 0x2001) throw CameraResponse(result.response.code)
            sink.flush()
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            activeListener?.onLog("视频下载失败: ${e.message}")
            false
        } finally {
            endWifiBoost("视频传输")
            if (wasLiveView && _isConnected.value && connection === storageConnection) startLiveView()
        }
    }
}



/** PTP 字符串（1 字节长度 + UTF‑16LE 字符，含结尾 0）→ 毫秒；解不出返回 null。 */
private fun parsePtpStringTime(bytes: ByteArray, offset: Int): Long? {
    if (offset < 0 || offset >= bytes.size) return null
    val len = bytes[offset].toInt() and 0xFF
    if (len <= 0 || offset + 1 + len * 2 > bytes.size) return null
    val raw = String(bytes, offset + 1, (len - 1) * 2, Charsets.UTF_16LE).trim()
    if (raw.isEmpty()) return null
    val fmt = java.text.SimpleDateFormat("yyyyMMdd'T'HHmmss", java.util.Locale.US)
    fmt.timeZone = java.util.TimeZone.getDefault()
    return runCatching { fmt.parse(raw)?.time }.getOrNull()
}