package com.lutcamera.lutcamerapro.network.nikon.ble

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import com.lutcamera.lutcamerapro.MainActivity

/**
 * 相机连接保活服务。
 *
 * 尼康的智能设备模式在相机休眠后仍会接受位置写入，但 Android 会把后台进程冻结；
 * Wi‑Fi / USB 的 PTP 长连接同样怕进程被回收。前台服务把同一进程钉住，
 * [BleGpsClient]、[NikonBleRemoteClient] 和 PTP 心跳都能继续跑。
 * 这个服务本身不持有连接，只负责把进程钉在当前状态。
 *
 * 前台服务只提高进程优先级，不保证 CPU 在深度休眠时继续调度。旧版在这里
 * 长期持有 PARTIAL_WAKE_LOCK（15 分钟、10 分钟续期），只要任一路连接在线，
 * 熄屏后 CPU 也很难睡。现在改成按场景的 60–120 秒短锁：握手、GPS 推送、
 * PTP 大文件传输时由调用方申请，结束自然超时释放；默认不申请电池优化白名单。
 */
class DoukBleKeepAliveService : Service() {

    private var latestText: String = "正在保持相机连接"

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        // 渠道已存在时也更新名字/描述，旧安装升级后文案保持一致
        val channel = NotificationChannel(
            CHANNEL_ID,
            "相机连接保活",
            NotificationManager.IMPORTANCE_LOW
        )
        channel.description = "保持蓝牙 GPS、蓝牙遥控或 Wi‑Fi / USB 相机连接不被系统冻结"
        manager.createNotificationChannel(channel)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestText = intent?.getStringExtra(EXTRA_TEXT) ?: latestText
        val holdMs = intent?.getLongExtra(EXTRA_BRIEF_WAKELOCK_MS, 0L) ?: 0L
        if (holdMs > 0L) {
            holdBriefWakeLock(this, holdMs, "前台服务启动窗口")
        }
        val notification = buildNotification(latestText)
        startForeground(NOTIFICATION_ID, notification)
        return START_STICKY
    }

    /**
     * 用户在最近任务里划掉应用时，START_STICKY 不保证立即重建。
     * 这里抓紧进程还活着的窗口再把自己拉起来；失败就交给系统重建。
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        val restart = Intent(this, DoukBleKeepAliveService::class.java)
            .putExtra(EXTRA_TEXT, latestText)
        runCatching {
            startForegroundService(restart)
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        releaseBriefWakeLock()
        super.onDestroy()
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    private fun buildNotification(text: String): Notification {
        val builder = Notification.Builder(this, CHANNEL_ID)
        val contentIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pending = PendingIntent.getActivity(
            this,
            0,
            contentIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return builder
            .setContentTitle("连镜")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_mylocation)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setContentIntent(pending)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "douk_ble_gps"
        private const val NOTIFICATION_ID = 1201
        const val EXTRA_TEXT = "text"
        const val EXTRA_BRIEF_WAKELOCK_MS = "brief_wakelock_ms"

        private const val MIN_BRIEF_WAKE_MS = 60_000L
        private const val MAX_BRIEF_WAKE_MS = 120_000L
        private var briefWakeLock: PowerManager.WakeLock? = null
        private var briefWakeLockAt = 0L

        fun start(context: Context, text: String) {
            val intent = Intent(context, DoukBleKeepAliveService::class.java)
                .putExtra(EXTRA_TEXT, text)
            // 后台时 startForegroundService 可能被系统拒绝；不能让保活失败反过来崩溃界面
            runCatching {
                context.startForegroundService(intent)
            }
        }

        /**
         * 60–120 秒的手持窗口：BLE 握手、GPS 推送、PTP 大文件传输时调用。
         * 不长期续期；同一进程里重复调用会按最后一次事件重新计时。
         */
        @Synchronized
        fun holdBriefWakeLock(context: Context, durationMs: Long = 90_000L, reason: String = "") {
            val ms = durationMs.coerceIn(MIN_BRIEF_WAKE_MS, MAX_BRIEF_WAKE_MS)
            val now = SystemClock.elapsedRealtime()
            runCatching {
                val pm = context.applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
                    ?: return
                val existing = briefWakeLock
                // 半窗口内重复事件只算一次，避免每拍 TIME/GEO 都把锁从头续满。
                if (existing?.isHeld == true && now - briefWakeLockAt < ms / 2) return
                if (existing?.isHeld == true) existing.release()
                val lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LianJing:Brief")
                lock.setReferenceCounted(false)
                lock.acquire(ms)
                briefWakeLock = lock
                briefWakeLockAt = now
                com.lutcamera.lutcamerapro.log.DoukLog.i(
                    "KeepAlive", "BRIEF_WAKE", "reason" to reason, "ms" to ms
                )
            }
        }

        @Synchronized
        private fun releaseBriefWakeLock() {
            runCatching { briefWakeLock?.takeIf { it.isHeld }?.release() }
            briefWakeLock = null
            briefWakeLockAt = 0L
        }

        fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, DoukBleKeepAliveService::class.java)) }
        }

        /** 是否已加入系统电池优化白名单；MIUI 还会额外冻结未授权应用。 */
        fun isBatteryOptimizationIgnored(context: Context): Boolean {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
            return pm.isIgnoringBatteryOptimizations(context.packageName)
        }

        /**
         * 用户主动点「去设置」时才申请电池优化白名单；连接相机、启动服务时都不自动弹。
         * 部分 ROM 没有这个系统弹窗，会直接抛 ActivityNotFound；这时退回应用详情页。
         */
        @SuppressLint("BatteryLife")
        fun requestIgnoreBatteryOptimizations(context: Context) {
            val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                .setData(Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (runCatching { context.startActivity(direct) }.isSuccess) return
            openAppDetails(context)
        }

        /** 打开系统应用详情页：小米的自启动、省电策略都在这一页附近。 */
        fun openAppDetails(context: Context) {
            val details = Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching { context.startActivity(details) }
        }

        fun formatBatteryStatus(context: Context): String =
            if (isBatteryOptimizationIgnored(context)) "已加入电池优化白名单"
            else "未加入；默认不申请，只有你点「去设置」才会加"
    }
}

