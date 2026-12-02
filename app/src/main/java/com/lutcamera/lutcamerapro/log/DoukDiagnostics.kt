package com.lutcamera.lutcamerapro.log

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import com.lutcamera.lutcamerapro.BuildConfig
import org.acra.file.ReportLocator
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 诊断包：把用户真正需要发给开发者的东西打成一个 ZIP。
 *
 * 包含：README、设备信息、结构化日志、xLog 文件日志、ACRA 崩溃报告、当前设置快照。
 * 不包含：相机照片、LUT 原文件、账号 token。
 */
object DoukDiagnostics {

    private const val MAX_FILES_PER_DIR = 40

    /**
     * 反馈现场里最有用的几项。相机机型/连接方式由 UI 在生成诊断包时传入，
     * 手机机型与 Android 版本在这里直接读 [Build]，不需要用户手填。
     */
    data class Meta(
        val cameraModel: String = "",
        val connectionMode: String = "",
        val protocolLabel: String = ""
    )

    /**
     * 生成到 cache/diagnostics，返回文件；调用方负责在 IO 线程调用。
     * [issue] 是用户在「反馈与建议」里填的问题描述，会原样放进 issue.txt，
     * 邮件正文也会带上，避免只有一堆日志、没有现场说明。
     */
    fun build(context: Context, issue: String = "", meta: Meta = Meta()): File {
        // 日志是异步落盘的，先等队列写完，否则会漏掉用户刚点过的那几步。
        DoukLog.flushForDiagnostics()
        val dir = File(context.cacheDir, "diagnostics").apply { mkdirs() }
        // 只保留最近 3 个诊断包，避免缓存无限增长
        dir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(3)?.forEach { it.delete() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val file = File(dir, "lianjing-diagnostics-$stamp.zip")
        ZipOutputStream(FileOutputStream(file)).use { zip ->
            addText(zip, "README.txt", readme(context, stamp))
            addText(zip, "issue.txt", issueText(context, issue, stamp, meta))
            addText(zip, "summary.txt", diagnosticSummary(context, issue, meta))
            addText(zip, "device-info.txt", deviceInfo(context))
            addText(zip, "settings/preset.json", settingsJson(context))
            addDir(zip, File(context.filesDir, "douk-logs"), "logs")
            addDir(zip, File(context.filesDir, "xlog"), "xlog")
            // ACRA 5.x 的存放目录由 ReportLocator 决定，不再猜目录名
            runCatching {
                val locator = ReportLocator(context)
                addDir(zip, locator.unapprovedFolder, "acra/unapproved")
                addDir(zip, locator.approvedFolder, "acra/approved")
            }
        }
        return file
    }

    /** 导出到用户通过 SAF 选定的位置；issue 会写进 issue.txt。 */
    fun exportTo(context: Context, uri: Uri, issue: String = "", meta: Meta = Meta()): Result<File> = runCatching {
        val file = build(context, issue, meta)
        val out = context.contentResolver.openOutputStream(uri, "wt")
            ?: context.contentResolver.openOutputStream(uri)
            ?: error("无法写入所选文件")
        out.use { target ->
            file.inputStream().use { it.copyTo(target) }
        }
        DoukLog.i("Diagnostics", "EXPORT", "bytes" to file.length())
        file
    }

    /**
     * 生成诊断包并以附件形式拉起邮件客户端。
     * 用 ACTION_SEND 而不是 ACTION_SENDTO：mailto: 不支持 EXTRA_STREAM，附件会丢。
     */
    fun email(
        context: Context,
        to: String,
        subject: String,
        body: String,
        issue: String = "",
        meta: Meta = Meta()
    ): Result<File> = runCatching {
        val file = build(context, issue, meta)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_EMAIL, arrayOf(to))
            putExtra(Intent.EXTRA_SUBJECT, subject)
            putExtra(Intent.EXTRA_TEXT, body)
            putExtra(Intent.EXTRA_STREAM, uri)
            clipData = android.content.ClipData.newRawUri("连镜 diagnostics", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(intent, "发送连镜反馈邮件").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(chooser)
        file
    }

    /** 直接拉起系统分享面板，用户选微信/邮件即可把 ZIP 发给开发者。 */
    fun share(context: Context, meta: Meta = Meta()): Result<File> = runCatching {
        val file = build(context, meta = meta)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(
                Intent.EXTRA_SUBJECT,
                "连镜诊断日志 ${BuildConfig.VERSION_NAME} / ${Build.MODEL}"
            )
            putExtra(
                Intent.EXTRA_TEXT,
                "请把附件一起发送。日志不含照片和 LUT 原文件，含设备信息、连接记录、相机协议交互和崩溃堆栈。"
            )
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        val chooser = Intent.createChooser(intent, "发送连镜诊断日志").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(chooser)
        file
    }

    private fun issueText(context: Context, issue: String, stamp: String, meta: Meta): String = buildString {
        appendLine("连镜 问题反馈")
        appendLine("生成时间：$stamp")
        appendLine("版本：${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        appendLine()
        appendLine("【设备与连接】")
        appendLine(deviceFacts(meta).trimEnd())
        appendLine()
        appendLine("【具体问题｜建议】")
        appendLine("（写清楚现象、复现步骤、期望结果；只写建议也可以）")
        appendLine(issue.trim().ifBlank { "（用户未填写，请结合 summary.txt 与 logs/ 定位）" })
    }

    /** 自动识别项：相机型号由 UI 传入，手机型号/Android 版本直接读系统。 */
    private fun deviceFacts(meta: Meta): String = buildString {
        appendLine("相机机型：${meta.cameraModel.trim().ifBlank { "未连接相机 / 未识别到型号" }}")
        appendLine("手机机型：${Build.MANUFACTURER} ${Build.MODEL}")
        appendLine("Android：${Build.VERSION.RELEASE}（SDK ${Build.VERSION.SDK_INT}）")
        appendLine("连接方式：${meta.connectionMode.trim().ifBlank { "未连接" }}")
        if (meta.protocolLabel.isNotBlank()) appendLine("协议档案：${meta.protocolLabel.trim()}")
    }

    /**
     * 诊断摘要：邮件里最先看的一页。只取最近两次会话，避免把几 MB 日志甩给开发者。
     * 先给「错误 / 警告 / 关键流程」，再给最后 40 行，足够还原用户点了什么、卡在哪。
     */
    private fun diagnosticSummary(context: Context, issue: String, meta: Meta): String = buildString {
        appendLine("连镜 诊断摘要")
        appendLine("生成时间：${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())}")
        appendLine("版本：${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        appendLine()
        appendLine("【设备与连接】")
        appendLine(deviceFacts(meta).trimEnd())
        appendLine()
        appendLine("【具体问题｜建议】")
        appendLine(issue.trim().ifBlank { "（未填写）" })
        appendLine()
        val dir = File(context.filesDir, "douk-logs")
        val sessions = dir.listFiles()
            ?.filter { it.isFile && it.name.startsWith("session-") && it.length() > 0L }
            ?.sortedByDescending { it.lastModified() }
            ?.take(2)
            .orEmpty()
        if (sessions.isEmpty()) {
            appendLine("没有找到会话日志。")
            return@buildString
        }
        sessions.forEachIndexed { index, file ->
            val lines = runCatching { file.readLines() }.getOrDefault(emptyList())
            val label = if (index == 0) "本次会话" else "上一次会话"
            appendLine("══ $label · ${file.name} · ${lines.size} 行 ══")
            val keyLines = lines.filter { isKeyLogLine(it) }.takeLast(100)
            appendLine("关键事件（错误 / 警告 / 连接 / 拍摄 / 传输 / 导出，最后 ${keyLines.size} 条）：")
            if (keyLines.isEmpty()) appendLine("（无）") else keyLines.forEach { appendLine(it) }
            appendLine()
            appendLine("最后 40 行原文：")
            lines.takeLast(40).forEach { appendLine(it) }
            appendLine()
        }
    }

    /** 日志行形如 `11-15 22:19:30.252 W/Scan: NOT_FOUND ...`；优先抓 W/E 与关键流程。 */
    private fun isKeyLogLine(line: String): Boolean {
        if (Regex("""\s[WE]/""").containsMatchIn(line)) return true
        val upper = line.uppercase(Locale.US)
        return KEY_LOG_WORDS.any { upper.contains(it) }
    }

    private val KEY_LOG_WORDS = listOf(
        "ERROR", "WARN", "FAIL", "TIMEOUT", "EXCEPTION", "CRASH", "ANR",
        "PREFLIGHT", "CONNECT", "DISCONNECT", "PAIR", "HANDSHAKE",
        "SHUTTER", "CAPTURE", "TRANSFER", "DOWNLOAD", "UPLOAD", "IMPORT", "EXPORT",
        "LIVE", "LUT", "HDR", "FTP", "PTP", "BLE", "GPS"
    )

    private fun readme(context: Context, stamp: String): String = buildString {
        appendLine("连镜 诊断包")
        appendLine("生成时间：$stamp")
        appendLine("版本：${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        appendLine()
        appendLine("目录说明：")
        appendLine("- issue.txt  自动识别的相机/手机/连接方式，以及你填写的具体问题或建议")
        appendLine("- summary.txt 本次与上次会话的关键事件、错误警告和最后操作，先看这个")
        appendLine("- logs/      结构化运行日志，每次启动一份，记录连接/传输/图库/蓝牙 GPS 关键事件")
        appendLine("- xlog/      底层文件日志，按天分文件，用于进程异常退出前的最后现场")
        appendLine("- acra/      ACRA 崩溃报告（堆栈、机型、系统、logcat 尾部）")
        appendLine("- settings/  当前设置快照（预设 JSON，不含照片和 LUT 文件）")
        appendLine()
        appendLine("隐私说明：")
        appendLine("包内不包含相机照片、视频、LUT 原文件、账号密码。")
        appendLine("连接日志会包含相机 IP、蓝牙设备名、相机返回码，用于定位连接问题。")
        appendLine("如果介意，可在发送前解压删除 xlog/ 或 acra/。")
    }

    private fun deviceInfo(context: Context): String = buildString {
        appendLine("应用包名：${context.packageName}")
        appendLine("版本：${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
        appendLine("生成时间：${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())}")
        appendLine("时区：${TimeZone.getDefault().id}")
        appendLine("语言：${Locale.getDefault().toLanguageTag()}")
        appendLine("厂商：${Build.MANUFACTURER}")
        appendLine("机型：${Build.MODEL}")
        appendLine("产品：${Build.PRODUCT}")
        appendLine("Android：${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
        appendLine("ABI：${Build.SUPPORTED_ABIS.joinToString()}")
        appendLine("屏幕：${context.resources.displayMetrics.widthPixels}x${context.resources.displayMetrics.heightPixels} @ ${context.resources.displayMetrics.densityDpi}dpi")
        appendLine("日志目录：${File(context.filesDir, "douk-logs").absolutePath}")
        appendLine("xLog 目录：${File(context.filesDir, "xlog").absolutePath}")
        appendLine("ACRA 目录：${runCatching { ReportLocator(context).unapprovedFolder.absolutePath }.getOrElse { "未初始化" }}")
    }

    private fun settingsJson(context: Context): String {
        val out = ByteArrayOutputStream()
        DoukPreset.export(context, out, DoukPreset.allSelection())
        return out.toString(Charsets.UTF_8.name())
    }

    private fun addText(zip: ZipOutputStream, name: String, text: String) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(text.toByteArray(Charsets.UTF_8))
        zip.closeEntry()
    }

    private fun addDir(zip: ZipOutputStream, dir: File, prefix: String) {
        if (!dir.isDirectory) return
        dir.listFiles()
            ?.filter { it.isFile && it.length() > 0 }
            ?.sortedByDescending { it.lastModified() }
            ?.take(MAX_FILES_PER_DIR)
            ?.forEach { file ->
                val entryName = "$prefix/${file.name}"
                runCatching {
                    zip.putNextEntry(ZipEntry(entryName))
                    file.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }.onFailure { runCatching { zip.closeEntry() } }
            }
    }

    /** 给 UI 用的安全分享入口：IO 失败时返回异常，由调用方 Toast。 */
    fun shareSafely(context: Context, meta: Meta = Meta()): String = runCatching {
        share(context, meta)
        "诊断日志已生成，正在打开分享面板"
    }.getOrElse { "生成诊断日志失败：${it.message}" }

    fun exportSafely(context: Context, uri: Uri, issue: String = "", meta: Meta = Meta()): String = runCatching {
        exportTo(context, uri, issue, meta).getOrThrow()
        "诊断日志已导出"
    }.getOrElse { "导出诊断日志失败：${it.message}" }

    /** 兼容 API：把 ZIP 写到任意流，便于测试。 */
    fun writeTo(context: Context, out: OutputStream) {
        build(context).inputStream().use { it.copyTo(out) }
    }
}
