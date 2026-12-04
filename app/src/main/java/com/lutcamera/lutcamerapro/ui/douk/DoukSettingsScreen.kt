package com.lutcamera.lutcamerapro.ui.douk

import android.app.Activity
import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.BackHandler
import com.lutcamera.lutcamerapro.network.nikon.ble.DoukBleKeepAliveService
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.ArrowDownward
import androidx.compose.material.icons.rounded.ArrowUpward
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.DragHandle
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.produceState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import kotlin.math.roundToInt
import com.lutcamera.lutcamerapro.R
import com.lutcamera.lutcamerapro.log.DoukDiagnostics
import com.lutcamera.lutcamerapro.log.DoukLog
import com.lutcamera.lutcamerapro.log.DoukPreset
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipInputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val APP_VERSION = com.lutcamera.lutcamerapro.BuildConfig.VERSION_NAME
private const val FEEDBACK_MAIL = "lianjingup@outlook.com"

/**
 * 把「支持作者」页的赞赏码原图写入系统相册。
 * 图片来自 drawable-nodpi 的完整原图（1280×1280），这里不做任何裁切或缩放。
 */
internal fun saveSupportQrToGallery(context: Context, bitmap: Bitmap): Boolean {
    val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
    val name = "lianjing-support-$stamp.jpg"
    val resolver = context.contentResolver
    val values = ContentValues().apply {
        put(MediaStore.Images.Media.DISPLAY_NAME, name)
        put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
        put(
            MediaStore.Images.Media.RELATIVE_PATH,
            Environment.DIRECTORY_PICTURES + "/连镜"
        )
        put(MediaStore.Images.Media.IS_PENDING, 1)
    }
    return try {
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: return false
        val output = resolver.openOutputStream(uri)
        if (output == null) {
            resolver.delete(uri, null, null)
            return false
        }
        val written = output.use { stream ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, 96, stream)
        }
        if (!written) {
            resolver.delete(uri, null, null)
            return false
        }
        resolver.update(
            uri,
            ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) },
            null,
            null
        )
        true
    } catch (_: Exception) {
        false
    }
}

/** 导入滤镜可归入的分类；内置滤镜固定「自带」。 */
private val FILTER_CATEGORIES = listOf("未分类", "人像", "风光", "胶片", "黑白", "自定义")

private fun resourceFlexible(file: File): Boolean {
    val ext = file.extension.lowercase()
    if (ext !in setOf("np3", "ncp", "np2")) return false
    return runCatching { PictureControlCodec.isFlexibleColor(file.readBytes()) }.getOrDefault(false)
}

/**
 * 资源页的一组文件（LUT 或 滤镜）。适用范围按类型固定：
 * 滤镜只用于图片，LUT 可用于图片和视频，这里不再提供手选入口。
 */
@Composable
private fun ResourceGroup(
    title: String,
    subtitle: String = "",
    files: List<File>,
    tick: Int,
    onDelete: (File) -> Unit,
    onRename: (File) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = DoukColors.textPrimary)
        if (subtitle.isNotBlank()) {
            Text(subtitle, fontSize = 11.sp, color = DoukColors.textTertiary)
        }
        Spacer(modifier = Modifier.height(8.dp))
        if (files.isEmpty()) {
            SettingCard {
                Text(
                    "这一类还没有文件。",
                    fontSize = 12.sp,
                    color = DoukColors.textTertiary,
                    modifier = Modifier.padding(14.dp)
                )
            }
        } else {
            SettingCard {
            files.forEachIndexed { index, f ->
                if (index > 0) SettingDivider()
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(f.name, fontSize = 14.sp, color = DoukColors.textPrimary)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    DoukPrefs.readableSize(f.length()),
                                    fontSize = 11.sp,
                                    color = DoukColors.textSecondary
                                )
                                if (resourceFlexible(f)) {
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        "灵活颜色 · 曲线近似",
                                        fontSize = 10.sp,
                                        color = Color(0xFFC77A1E),
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(percent = 50))
                                            .background(Color(0xFFFFEEDC))
                                            .padding(horizontal = 8.dp, vertical = 3.dp)
                                    )
                                }
                            }
                        }
                        TextButton(onClick = { onRename(f) }) {
                            Text("重命名", fontSize = 12.sp, color = DoukColors.textSecondary)
                        }
                        TextButton(onClick = { onDelete(f) }) {
                            Text("删除", fontSize = 12.sp, color = DoukColors.textSecondary)
                        }
                    }
                }
            }
        }
        }
        // tick 仅用于让 Compose 认识「已变更」，实际数据来自 DoukPrefs
        if (tick < 0) Spacer(modifier = Modifier.size(0.dp))
    }
}

/** 一个「标题 + 若干选项」的选择弹窗，设置页里十几种下拉都用它，避免重复写 AlertDialog */
private data class ValuePick(
    val title: String,
    val options: List<String>,
    val current: String,
    val onPick: (String) -> Unit
)

@Composable
fun DoukSettingsScreen(state: DoukState) {
    val context = LocalContext.current
    // 设置主页的滚动位置必须比二级页活得久：
    // 以前 rememberScrollState() 写在主页分支里，进二级页就出组合、返回后回到顶部。
    val settingsScroll = rememberScrollState()

    // ===== 设备 =====
    var autoConnect by remember { mutableStateOf(DoukPrefs.autoConnectKnown) }
    var known by remember { mutableStateOf(DoukPrefs.knownDevices()) }
    var showAddButton by remember { mutableStateOf(DoukPrefs.showAddDeviceButton) }
    // 蓝牙：连接过的设备 / 默认设备（不再提供「连上相机后自动连蓝牙」：尼康同一时间只允许一路连接）
    var bleKnown by remember { mutableStateOf(DoukPrefs.bleDevices()) }
    var bleDefault by remember { mutableStateOf(DoukPrefs.bleDefaultName) }
    var showBle by remember { mutableStateOf(false) }
    var showBleGpsCard by remember { mutableStateOf(DoukPrefs.showBleGpsCard) }
    var showBleRemoteCard by remember { mutableStateOf(DoukPrefs.showBleRemoteCard) }

    // ===== 下载 =====
    var autoDl by remember { mutableStateOf(DoukPrefs.autoDownload) }
    var dlSize by remember { mutableStateOf(DoukPrefs.downloadSize) }
    var dlFormat by remember { mutableStateOf(DoukPrefs.downloadFormat) }
    var dlDir by remember { mutableStateOf(DoukPrefs.downloadDir) }
    var lockedOnly by remember { mutableStateOf(DoukPrefs.lockedOnly) }
    var lkSize by remember { mutableStateOf(DoukPrefs.lockedSize) }
    var lkFormat by remember { mutableStateOf(DoukPrefs.lockedFormat) }
    var lkDir by remember { mutableStateOf(DoukPrefs.lockedDir) }
    var dlVideoSize by remember { mutableStateOf(DoukPrefs.downloadVideoSize) }
    var dlVideoFormat by remember { mutableStateOf(DoukPrefs.downloadVideoFormat) }
    var lkVideoSize by remember { mutableStateOf(DoukPrefs.lockedVideoSize) }
    var lkVideoFormat by remember { mutableStateOf(DoukPrefs.lockedVideoFormat) }
    var lkAuto by remember { mutableStateOf(DoukPrefs.lockedAutoImport) }
    var lkAsk by remember { mutableStateOf(DoukPrefs.lockedAskBeforeImport) }
    var lkNewOnly by remember { mutableStateOf(DoukPrefs.lockedNewOnly) }
    /** 下载二级页：null = 设置主页；"auto" = 自动下载；"locked" = 下载保护文件 */
    var downloadPage by remember { mutableStateOf<String?>(null) }
    var saveFormat by remember { mutableStateOf(DoukPrefs.saveFormat) }
    // 图库默认打开来源：相机内 / 应用内 / 手机内
    var galleryDefault by remember { mutableStateOf(DoukPrefs.galleryDefaultSource) }
    var galleryLoadAll by remember { mutableStateOf(DoukPrefs.galleryLoadAll) }
    var galleryOriginal by remember { mutableStateOf(DoukPrefs.galleryShowOriginal) }
    // 参数卡片分组：卡片列表页 / 单卡编辑页共用的模式与当前卡 id
    var groupMode by remember { mutableStateOf(CaptureMode.STILL) }
    var editingGroupId by remember { mutableStateOf<String?>(null) }

    // ===== 通用 =====
    var language by remember { mutableStateOf(DoukPrefs.language) }
    var darkMode by remember { mutableStateOf(DoukPrefs.darkMode) }
    var themeColor by remember { mutableStateOf(DoukPrefs.themeColor) }
    var glass by remember { mutableStateOf(DoukPrefs.glassEffect) }
    var uiContrast by remember { mutableFloatStateOf(DoukPrefs.uiContrast) }
    var previewOnCapture by remember { mutableStateOf(DoukPrefs.capturePreview) }
    var photoPath by remember { mutableStateOf(DoukPrefs.cameraPhotoPath) }
    var showPhotoSheet by remember { mutableStateOf(false) }
    var showPhotoDelete by remember { mutableStateOf(false) }
    var lutCount by remember { mutableStateOf(0) }
    var lutBytes by remember { mutableStateOf(0L) }
    var filterFiles by remember { mutableStateOf(listOf<String>()) }
    var categoryTick by remember { mutableStateOf(0) }
    var renameTarget by remember { mutableStateOf<File?>(null) }
    var renameText by remember { mutableStateOf("") }

    // 目录扫描是 IO：首帧不要在主线程数文件，先给 0 再异步补上
    LaunchedEffect(Unit) {
        withContext(Dispatchers.IO) {
            val list = DoukPrefs.importedResources(context)
            val bytes = DoukPrefs.dirSize(DoukPrefs.lutDir(context))
            withContext(Dispatchers.Main) {
                lutCount = list.size
                lutBytes = bytes
                filterFiles = list.map { it.name }
            }
        }
    }

    // ===== 弹窗状态 =====
    var pick by remember { mutableStateOf<ValuePick?>(null) }
    var showKnown by remember { mutableStateOf(false) }
    /** 通用与控制面板的二级页：null = 设置主页；其余是各个独立全屏页 */
    var subPage by remember { mutableStateOf<String?>(null) }
    var showUpdate by remember { mutableStateOf(false) }
    var showChangelog by remember { mutableStateOf(false) }
    var showTerms by remember { mutableStateOf(false) }
    var showDonate by remember { mutableStateOf(false) }
    var showAbout by remember { mutableStateOf(false) }
    var showFeedback by remember { mutableStateOf(false) }
    /** 关于页里的二级内容（更新/日志/条款/捐赠）同样走整屏页，不再弹窗 */
    var aboutInfo by remember { mutableStateOf<String?>(null) }

    // 设备页相机实物照片：选一张存进应用私有目录，设备页与设置页共用
    val photoPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            val dst = File(context.filesDir, "camera-photo.jpg")
            runCatching {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    dst.outputStream().use { output -> input.copyTo(output) }
                }
            }
            DoukPrefs.cameraPhotoPath = dst.absolutePath
            photoPath = dst.absolutePath
            state.photoVersion++
            Toast.makeText(context, "已更换设备页相机照片", Toast.LENGTH_SHORT).show()
        }
    }

    // ===== 资源导入 =====
    // 一个入口同时接 LUT / 尼康滤镜 / ZIP 压缩包，多选后按扩展名自动归类
    val resourceScope = rememberCoroutineScope()
    var resourceImporting by remember { mutableStateOf(false) }
    var resourceTab by remember { mutableStateOf("LUT") }
    // 导入完成后若有灵活颜色文件，用一张明确的提示卡说明“内存卡无损、应用导入有损”，
    // 不再只靠一条会被底栏挡住的 Toast。
    var flexibleImportTip by remember { mutableStateOf(0) }
    // 同名文件先问一句：用户确认后才导入，且只保留两份、不覆盖旧文件。
    var pendingResourceImport by remember { mutableStateOf<List<Uri>?>(null) }
    var duplicateResourceNames by remember { mutableStateOf<List<String>>(emptyList()) }

    fun refreshResourceState() {
        lutCount = DoukPrefs.importedResources(context).size
        lutBytes = DoukPrefs.dirSize(DoukPrefs.lutDir(context))
        filterFiles = DoukPrefs.importedResources(context).map { it.name }
    }

    fun runResourceImport(uris: List<Uri>) {
        resourceScope.launch {
            resourceImporting = true
            val result = withContext(Dispatchers.IO) { importResourceUris(context, uris) }
            refreshResourceState()
            resourceImporting = false
            val msg = buildString {
                append("已导入 ${result.imported} 个文件")
                if (result.filtered > 0) append("，跳过 ${result.filtered} 个不支持的文件")
                if (result.failed > 0) append("，${result.failed} 个失败")
            }
            Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
            if (result.flexible > 0) flexibleImportTip = result.flexible
        }
    }

    val resourceImportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        resourceScope.launch {
            resourceImporting = true
            val duplicates = withContext(Dispatchers.IO) { resourceDuplicateNames(context, uris) }
            if (duplicates.isNotEmpty()) {
                // 先停在询问这一步，不写任何文件；用户点“继续导入”才真正落盘。
                pendingResourceImport = uris
                duplicateResourceNames = duplicates
                resourceImporting = false
                return@launch
            }
            runResourceImport(uris)
        }
    }

    // ===== 预设导入 / 导出 =====
    var showPresetExport by remember { mutableStateOf(false) }
    var presetSelection by remember { mutableStateOf(DoukPreset.allSelection()) }
    val scope = rememberCoroutineScope()

    val presetExportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        DoukPreset.exportBundle(context, out, presetSelection).getOrThrow()
                    } ?: error("无法写入所选文件")
                }
            }
            Toast.makeText(
                context,
                result.fold(
                    { "预设包已导出（含 LUT/滤镜文件），可在另一台设备导入" },
                    { "导出预设失败：${it.message}" }
                ),
                Toast.LENGTH_LONG
            ).show()
            if (result.isSuccess) showPresetExport = false
        }
    }

    val presetImportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        DoukPreset.import(context, input).getOrThrow()
                    } ?: error("无法读取所选文件")
                }
            }
            result.onSuccess { (count, names) ->
                Toast.makeText(
                    context,
                    "已导入 $count 组：${names.joinToString("、")}",
                    Toast.LENGTH_LONG
                ).show()
                // 设置页大量 remember 状态，重建一次 Activity 才能全部刷新
                context.findActivity()?.recreate()
            }.onFailure {
                Toast.makeText(context, "导入预设失败：${it.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    // 保存诊断包的 SAF 回调发生在选择器返回之后，先把用户填的问题描述暂存下来
    var pendingDiagnosticIssue by remember { mutableStateOf("") }
    val diagnosticsExportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val meta = diagnosticMeta(state)
            val issue = pendingDiagnosticIssue
            val msg = withContext(Dispatchers.IO) {
                DoukDiagnostics.exportSafely(context, uri, issue, meta)
            }
            Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
        }
    }

    // 灵活颜色优化校准：导入完成就明确提示一次，避免用户以为 App 导入和内存卡导入等价。
    if (flexibleImportTip > 0) {
        DoukAlertDialog(
            onDismissRequest = { flexibleImportTip = 0 },
            title = { Text("灵活颜色仅内存卡无损") },
            text = {
                Text(
                    "本次导入的 $flexibleImportTip 个优化校准文件含尼康灵活颜色（Flexible Color）。" +
                        "这种文件只有把文件放进相机内存卡、在机身上导入，才能完整保留色彩配方；" +
                        "通过 App 导入机身时只保留曲线与基础参数，效果会有一定损失。"
                )
            },
            confirmButton = {
                TextButton(onClick = { flexibleImportTip = 0 }) {
                    Text("知道了", color = DoukColors.accent)
                }
            }
        )
    }

    // 同名文件导入确认：不覆盖旧文件，确认后新文件自动加 (2)、(3)。
    val pendingImport = pendingResourceImport
    if (pendingImport != null) {
        val preview = duplicateResourceNames.take(3).joinToString("、")
        val more = if (duplicateResourceNames.size > 3) " 等 ${duplicateResourceNames.size} 个" else ""
        DoukAlertDialog(
            onDismissRequest = {
                pendingResourceImport = null
                duplicateResourceNames = emptyList()
            },
            title = { Text("资源库已有同名文件") },
            text = {
                Text(
                    "发现同名文件：$preview$more。\n\n" +
                        "继续导入会保留两份：旧文件原样不动，新文件自动编号（如 名称 (2).np3）。"
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingResourceImport = null
                    duplicateResourceNames = emptyList()
                    runResourceImport(pendingImport)
                }) {
                    Text("继续导入", color = DoukColors.accent)
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    pendingResourceImport = null
                    duplicateResourceNames = emptyList()
                }) {
                    Text("取消", color = DoukColors.textSecondary)
                }
            }
        )
    }

    if (aboutInfo != null) {
        val back = { aboutInfo = null }
        when (aboutInfo) {
            "update" -> SettingsSubPage(title = "检查更新", onBack = back) {
                val context = LocalContext.current
                var result by remember { mutableStateOf<UpdateCenter.Result?>(null) }
                var checking by remember { mutableStateOf(false) }
                var downloading by remember { mutableStateOf(false) }
                var progress by remember { mutableIntStateOf(0) }
                // 下载细节：百分比 / 已下载 / 总量 / 速度，走 GitHub 时进度肉眼可见
                var progressDetail by remember { mutableStateOf("") }

                val runCheck: () -> Unit = {
                    if (!checking) {
                        scope.launch {
                            checking = true
                            result = UpdateCenter.check(APP_VERSION)
                            checking = false
                        }
                    }
                }
                LaunchedEffect(Unit) {
                    checking = true
                    result = UpdateCenter.check(APP_VERSION)
                    checking = false
                }

                SettingCard {
                    SettingRow(
                        if (checking) "正在检查…" else "立即检查",
                        "每次打开 App 都会自动检查；也可以现在从 GitHub 读取最新 Release",
                        enabled = !checking
                    ) { runCheck() }
                    SettingDivider()
                    SettingRow(
                        "百度网盘分享链接",
                        "GitHub 连不上时从这里下载，提取码 lk01；新版本会放进同一文件夹",
                        value = "打开"
                    ) {
                        runCatching {
                            context.startActivity(
                                Intent(Intent.ACTION_VIEW, Uri.parse(UpdateCenter.BAIDU_MIRROR_URL))
                            )
                        }.onFailure {
                            Toast.makeText(context, "没有可打开浏览器的应用", Toast.LENGTH_SHORT).show()
                        }
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))
                val lines = when (val r = result) {
                    null -> listOf("当前版本：$APP_VERSION", "正在检查最新版本…")
                    is UpdateCenter.Result.Success -> {
                        val info = r.info
                        buildList {
                            add("当前版本：$APP_VERSION")
                            if (info.isNewer) {
                                add("发现新版本：${info.version}")
                                if (info.apkSize > 0) add("安装包：${"%.1f".format(info.apkSize / 1048576.0)} MB")
                                if (info.publishedAt.isNotBlank()) add("发布日期：${info.publishedAt}")
                                if (info.apkUrl.isNullOrBlank()) {
                                    add("GitHub Release 没有提供 APK 直链，无法应用内下载。")
                                }
                                add("")
                                if (info.notes.isNotBlank()) {
                                    add("更新说明：")
                                    addAll(info.notes.lines().take(8))
                                }
                            } else {
                                add("已是最新版本：$APP_VERSION")
                                add("远端版本：${info.version}")
                                if (info.publishedAt.isNotBlank()) add("发布日期：${info.publishedAt}")
                                add("")
                                add("当前已是最新版本，无需更新。")
                            }
                        }
                    }
                    is UpdateCenter.Result.NoRelease -> listOf(
                        "当前版本：$APP_VERSION",
                        "GitHub 上还没有发布版本。",
                        r.message
                    )
                    is UpdateCenter.Result.Failure -> listOf(
                        "当前版本：$APP_VERSION",
                        "检查失败：${r.message}",
                        "检查网络后，点「立即检查」重试。"
                    )
                }
                InfoLines(lines)

                val info = (result as? UpdateCenter.Result.Success)?.info
                if (info != null && info.isNewer && !info.apkUrl.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(14.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .doukFlatSurface(RoundedCornerShape(18.dp))
                            .clickable(enabled = !downloading) {
                                scope.launch {
                                    downloading = true
                                    progress = 0
                                    progressDetail = "正在连接 GitHub…"
                                    val downloadResult = runCatching {
                                        UpdateCenter.download(context, info) { p ->
                                            progress = p.percent.coerceAtLeast(0)
                                            progressDetail = p.text()
                                        }
                                    }
                                    downloading = false
                                    progressDetail = ""
                                    downloadResult.onSuccess { file ->
                                        if (!UpdateCenter.install(context, file)) {
                                            Toast.makeText(
                                                context,
                                                "下载完成，请允许安装未知来源应用后重试",
                                                Toast.LENGTH_LONG
                                            ).show()
                                        }
                                    }.onFailure {
                                        if (it is kotlinx.coroutines.CancellationException) {
                                            Toast.makeText(context, "已取消下载", Toast.LENGTH_SHORT).show()
                                        } else {
                                            UpdateCenter.showBaiduFallback(context, it.message ?: "网络中断")
                                        }
                                    }
                                }
                            }
                            .padding(horizontal = 18.dp, vertical = 15.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (downloading) {
                                progressDetail.ifBlank { "正在下载 ${progress}%" }
                            } else "下载并安装最新版本",
                            style = DoukType.body,
                            color = DoukColors.textPrimary,
                            modifier = Modifier.weight(1f)
                        )
                        Icon(
                            imageVector = Icons.Rounded.ChevronRight,
                            contentDescription = null,
                            tint = DoukColors.textTertiary
                        )
                    }
                }
            }
            "changelog" -> SettingsSubPage(title = "更新日志", onBack = back) {
                InfoLines(changelogFor(APP_VERSION))
            }
            "terms" -> SettingsSubPage(title = "使用条款", onBack = back) {
                InfoLines(TERMS_LINES)
            }
            "donate" -> SettingsSubPage(title = "支持作者", onBack = back) {
                val context = LocalContext.current
                val scope = rememberCoroutineScope()
                val qr by produceState<Bitmap?>(initialValue = null) {
                    value = withContext(Dispatchers.IO) {
                        runCatching {
                            BitmapFactory.decodeResource(context.resources, R.drawable.lenslink_support_qr)
                        }.getOrNull()
                    }
                }
                var saving by remember { mutableStateOf(false) }
                var lastSaveAt by remember { mutableStateOf(0L) }
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        "连镜 由一个人维护，免费、无广告、无内购。",
                        style = DoukType.body,
                        color = DoukColors.textSecondary
                    )
                    Spacer(modifier = Modifier.height(14.dp))
                    val qrBitmap = qr
                    if (qrBitmap != null) {
                        Image(
                            bitmap = qrBitmap.asImageBitmap(),
                            contentDescription = "铜锣烧的赞赏码",
                            modifier = Modifier
                                .fillMaxWidth(0.86f)
                                .aspectRatio(1f)
                                .background(Color.White)
                                .pointerInput(qrBitmap) {
                                    detectTapGestures(
                                        onLongPress = {
                                            val now = System.currentTimeMillis()
                                            if (!saving && now - lastSaveAt > 1200L) {
                                                saving = true
                                                lastSaveAt = now
                                                scope.launch {
                                                    val ok = withContext(Dispatchers.IO) {
                                                        saveSupportQrToGallery(context, qrBitmap)
                                                    }
                                                    saving = false
                                                    Toast.makeText(
                                                        context,
                                                        if (ok) "赞赏码原图已保存到相册" else "保存失败，请稍后再试",
                                                        Toast.LENGTH_SHORT
                                                    ).show()
                                                }
                                            }
                                        }
                                    )
                                },
                            contentScale = ContentScale.Fit
                        )
                    } else {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(0.86f)
                                .aspectRatio(1f)
                                .background(Color(0xFFF3F4F6)),
                            contentAlignment = Alignment.Center
                        ) {
                            Text("正在载入赞赏码…", style = DoukType.label, color = DoukColors.textTertiary)
                        }
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        "长按图片可保存原图到系统相册，不裁切",
                        style = DoukType.label,
                        color = DoukColors.textTertiary
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        "赞赏完全自愿，不影响任何功能；不打赏也能用全部功能。",
                        style = DoukType.label,
                        color = DoukColors.textTertiary
                    )
                }
            }
        }
    } else if (showPresetExport) {
        PresetExportPanel(
            selection = presetSelection,
            onSelectionChange = { presetSelection = it },
            onBack = { showPresetExport = false },
            onExport = {
                val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
                presetExportLauncher.launch("lianjing-preset-$stamp.zip")
            }
        )
    } else if (showFeedback) {
        FeedbackPanel(
            onBack = { showFeedback = false },
            onSaveDiagnostics = { issue ->
                pendingDiagnosticIssue = issue
                val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
                diagnosticsExportLauncher.launch("lianjing-diagnostics-$stamp.zip")
            },
            onSendMail = { withLogs, issue ->
                val meta = diagnosticMeta(state)
                if (withLogs) {
                    scope.launch {
                        val msg = withContext(Dispatchers.IO) {
                            DoukDiagnostics.email(
                                context,
                                FEEDBACK_MAIL,
                                feedbackSubject(issue),
                                feedbackBody(issue, meta),
                                issue,
                                meta
                            ).fold(
                                { "已生成诊断包并拉起邮件客户端，请确认收件人后发送" },
                                { "发送失败：${it.message}" }
                            )
                        }
                        Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                    }
                } else {
                    sendFeedback(context, issue, meta)
                }
            }
        )
    } else if (showAbout) {
        AboutPanel(
            onBack = { showAbout = false },
            onCheckUpdate = { aboutInfo = "update" },
            onChangelog = { aboutInfo = "changelog" },
            onFeedback = { showFeedback = true },
            onTerms = { aboutInfo = "terms" },
            onDonate = { aboutInfo = "donate" },
            language = language,
            onLanguage = {
                showAbout = false
                subPage = "language"
            }
        )
    } else if (downloadPage == "auto") {
        DownloadPanel(
            title = "自动下载",
            enabledTitle = "自动下载图片与视频",
            enabledSubtitle = "连上相机后，把新拍的照片和视频自动回传到手机",
            enabled = autoDl,
            onEnabled = {
                autoDl = it
                DoukPrefs.autoDownload = it
                state.vm.setAutoTransfer(
                    it && (DoukPrefs.downloadFormat != "不下载" ||
                        DoukPrefs.downloadVideoFormat != "不下载")
                )
            },
            options = listOf(
                DownloadOption(
                    "图片大小",
                    "原图更清晰，缩略图更快",
                    dlSize,
                    listOf("原图", "仅缩略图")
                ) { v -> dlSize = v; DoukPrefs.downloadSize = v },
                DownloadOption(
                    "图片格式",
                    "选「不下载」就只回传视频，不接收相机里的 JPG/RAW",
                    dlFormat,
                    listOf("JPG", "JPG + RAW", "全部格式", "不下载")
                ) { v ->
                    dlFormat = v
                    DoukPrefs.downloadFormat = v
                    state.vm.setAutoTransfer(
                        autoDl && (v != "不下载" || DoukPrefs.downloadVideoFormat != "不下载")
                    )
                },
                DownloadOption(
                    "视频大小",
                    "原视频画质最好，缩略图更快",
                    dlVideoSize,
                    listOf("原视频", "仅缩略图")
                ) { v -> dlVideoSize = v; DoukPrefs.downloadVideoSize = v },
                DownloadOption(
                    "视频格式",
                    "选「不下载」就只回传图片",
                    dlVideoFormat,
                    listOf("MOV", "MP4", "全部格式", "不下载")
                ) { v ->
                    dlVideoFormat = v
                    DoukPrefs.downloadVideoFormat = v
                    state.vm.setAutoTransfer(
                        autoDl && (DoukPrefs.downloadFormat != "不下载" || v != "不下载")
                    )
                },
                DownloadOption(
                    "保存位置",
                    "App 相册或手机相册",
                    dlDir,
                    listOf("应用相册", "系统相册", "Download")
                ) { v -> dlDir = v; DoukPrefs.downloadDir = v }
            ),
            optionsEnabled = autoDl,
            onBack = { downloadPage = null }
        )
    } else if (downloadPage == "locked") {
        DownloadPanel(
            title = "下载保护文件",
            enabledTitle = "只下载相机里保护的文件",
            enabledSubtitle = "按相机的保护标记挑选",
            enabled = lockedOnly,
            onEnabled = {
                lockedOnly = it
                DoukPrefs.lockedOnly = it
                // 只保留顶部一个总开关：它同时决定「连接后自动导入」是否工作，
                // 不再在下面重复放一个「连接相机后导入保护照片」开关。
                lkAuto = it
                DoukPrefs.lockedAutoImport = it
                // 用户刚打开这个开关时，相机里已有的保护文件就是他要的文件。
                // 「仅连接后新增」的分界只用于之后的自动巡检，这里先无条件导入全部，
                // 否则已连接状态下打开开关什么都不会发生。
                if (it) {
                    state.vm.importLockedPhotos(onlyAfterConnect = false)
                }
            },
            options = listOf(
                DownloadOption(
                    "图片大小",
                    "原图更清晰，缩略图更快",
                    lkSize,
                    listOf("原图", "仅缩略图")
                ) { v -> lkSize = v; DoukPrefs.lockedSize = v },
                DownloadOption(
                    "图片格式",
                    "不下载图片时只导入视频",
                    lkFormat,
                    listOf("JPG", "RAW", "JPG + RAW", "全部格式", "不下载")
                ) { v -> lkFormat = v; DoukPrefs.lockedFormat = v },
                DownloadOption(
                    "视频大小",
                    "原视频画质最好，缩略图更快",
                    lkVideoSize,
                    listOf("原视频", "仅缩略图")
                ) { v -> lkVideoSize = v; DoukPrefs.lockedVideoSize = v },
                DownloadOption(
                    "视频格式",
                    "不下载视频时只导入图片",
                    lkVideoFormat,
                    listOf("MOV", "MP4", "全部格式", "不下载")
                ) { v -> lkVideoFormat = v; DoukPrefs.lockedVideoFormat = v },
                DownloadOption(
                    "保存位置",
                    "App 相册或手机相册",
                    lkDir,
                    listOf("应用相册", "系统相册", "Download")
                ) { v -> lkDir = v; DoukPrefs.lockedDir = v }
            ),
            optionsEnabled = lockedOnly,
            footnote = if (lockedOnly) {
                "自动导入已开启：" +
                    (if (lkNewOnly) "只导入连接后新增的保护文件" else "导入相机内全部保护文件") +
                    (if (lkAsk) "，导入前先确认。" else "。")
            } else {
                "总开关关闭：不会自动导入。"
            },
            extraContent = {
                SettingCard {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .alpha(if (lockedOnly) 1f else 0.38f)
                            .padding(horizontal = DoukSpace.md, vertical = 12.dp)
                    ) {
                        Text(
                            "导入范围",
                            style = DoukType.body,
                            fontWeight = FontWeight.Medium,
                            color = DoukColors.textPrimary
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            if (lkNewOnly) "只导入连接后新增的文件"
                            else "导入相机内所有已保护文件",
                            style = DoukType.caption,
                            color = DoukColors.textSecondary
                        )
                        Spacer(modifier = Modifier.height(9.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(
                                "相机内全部" to false,
                                "仅连接后新增" to true
                            ).forEach { (label, onlyNew) ->
                                val active = lkNewOnly == onlyNew
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(DoukShapes.pill)
                                        .background(
                                            if (active) DoukColors.accentSoft
                                            else DoukColors.surfaceMuted
                                        )
                                        .clickable(enabled = lockedOnly) {
                                            lkNewOnly = onlyNew
                                            DoukPrefs.lockedNewOnly = onlyNew
                                        }
                                        .padding(vertical = 9.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        label,
                                        style = DoukType.caption,
                                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                        color = if (active) DoukColors.accent else DoukColors.textSecondary
                                    )
                                }
                            }
                        }
                    }
                    SettingDivider()
                    SettingSwitchRow(
                        "导入前先询问",
                        "导入前先确认数量",
                        lkAsk,
                        enabled = lockedOnly
                    ) {
                        lkAsk = it
                        DoukPrefs.lockedAskBeforeImport = it
                    }
                }
                Spacer(modifier = Modifier.height(14.dp))
                SheetPrimaryButton(
                    "立即导入相机内的全部保护文件",
                    enabled = lockedOnly
                ) {
                    state.vm.importLockedPhotos(onlyAfterConnect = false)
                }
                if (state.vm.lockedImportStatus.isNotBlank()) {
                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        state.vm.lockedImportStatus,
                        fontSize = 12.sp,
                        color = DoukColors.textSecondary,
                        modifier = Modifier.padding(horizontal = DoukSpace.xxs)
                    )
                }
            },
            onBack = { downloadPage = null }
        )
    } else if (pick != null) {
        val p = pick!!
        SettingsSubPage(title = p.title, onBack = { pick = null }) {
            SettingCard {
                p.options.forEachIndexed { index, option ->
                    if (index > 0) SettingDivider()
                    val active = option == p.current
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                p.onPick(option)
                                pick = null
                            }
                            .padding(horizontal = 16.dp, vertical = 15.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            option,
                            fontSize = 14.sp,
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (active) DoukColors.accent else DoukColors.textPrimary,
                            modifier = Modifier.weight(1f)
                        )
                        if (active) {
                            Icon(
                                Icons.Rounded.Check,
                                contentDescription = null,
                                tint = DoukColors.accent,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(30.dp))
        }
    } else if (subPage != null) {
        val back: () -> Unit = { subPage = null }
        when (subPage) {
            // ===== 资源 · LUT 与滤镜 =====
            "editor" -> SettingsSubPage(title = "图像编辑", onBack = back) {
                var format by remember { mutableStateOf(DoukPrefs.editorFormat) }
                var quality by remember { mutableStateOf(DoukPrefs.editorQuality.toString()) }
                var preview by remember { mutableStateOf(DoukPrefs.editorPreview.toString()) }
                var grid by remember { mutableStateOf(DoukPrefs.editorGrid) }
                var compare by remember { mutableStateOf(DoukPrefs.editorCompare) }
                Text(
                    "这些是图库「编辑」页的默认行为。编辑本身的所有调节、曲线与滤镜都在编辑页里，保存时按这里选的格式和质量导出。",
                    fontSize = 12.sp,
                    color = DoukColors.textSecondary
                )
                Spacer(modifier = Modifier.height(16.dp))
                SettingCard {
                    SettingRow("导出格式", "JPG 体积小；PNG 无损", format) {
                        pick = ValuePick("导出格式", listOf("JPG", "PNG"), format) { v ->
                            format = v; DoukPrefs.editorFormat = v
                        }
                    }
                    SettingDivider()
                    SettingRow("导出质量", "只对 JPG 生效", "$quality%") {
                        pick = ValuePick("导出质量", listOf("90", "95", "100"), quality) { v ->
                            quality = v; DoukPrefs.editorQuality = v.toIntOrNull() ?: 95
                        }
                    }
                    SettingDivider()
                    SettingRow("预览分辨率", "滑动时的计算长边；保存仍用原图", "${preview}px") {
                        pick = ValuePick("预览分辨率", listOf("720", "1080", "1440", "2048", "3072", "4096"), preview) { v ->
                            preview = v; DoukPrefs.editorPreview = v.toIntOrNull() ?: 3072
                        }
                    }
                    SettingDivider()
                    SettingSwitchRow(
                        title = "显示九宫格",
                        subtitle = "编辑画面上叠一层三分线，方便构图",
                        checked = grid,
                        onCheckedChange = { grid = it; DoukPrefs.editorGrid = it }
                    )
                    SettingDivider()
                    SettingSwitchRow(
                        title = "按住对比原图",
                        subtitle = "长按画面时暂时显示未编辑的原图",
                        checked = compare,
                        onCheckedChange = { compare = it; DoukPrefs.editorCompare = it }
                    )
                    SettingDivider()
                    SettingRow(
                        "滤镜分类",
                        "给资源页导入的滤镜分组，编辑器按分类筛选",
                        "${filterFiles.size} 个"
                    ) { subPage = "filterCategory" }
                }
            }
            "picctrl" -> PicCtrlPage(vm = state.vm, onBack = back)
            "filterCategory" -> SettingsSubPage(title = "滤镜分类", onBack = back) {
                Text(
                    "只对资源页导入的滤镜生效。分类会出现在编辑器滤镜页顶部的分类条里，内置的 18 个滤镜固定在「自带」。",
                    fontSize = 12.sp,
                    color = DoukColors.textSecondary
                )
                Spacer(modifier = Modifier.height(16.dp))
                // 读取一次 tick，保证分类改动后这一页立即重绘
                val catTick = categoryTick
                if (catTick >= 0 && filterFiles.isEmpty()) {
                    SettingCard {
                        Text(
                            "还没有导入滤镜。先到「资源」页导入 .cube / .3dl / .look 或尼康 .NP3 / .NCP 文件。",
                            fontSize = 13.sp,
                            color = DoukColors.textTertiary,
                            modifier = Modifier.padding(16.dp)
                        )
                    }
                } else {
                    filterFiles.forEach { name ->
                        SettingCard {
                            Column(modifier = Modifier.padding(16.dp)) {
                                Text(name, fontSize = 14.sp, color = DoukColors.textPrimary)
                                Spacer(modifier = Modifier.height(10.dp))
                                FILTER_CATEGORIES.chunked(3).forEach { rowCats ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                                    ) {
                                        rowCats.forEach { cat ->
                                            val on = DoukPrefs.filterCategory(name) == cat
                                            Text(
                                                cat,
                                                fontSize = 12.sp,
                                                color = if (on) Color(0xFFE08A2E) else DoukColors.textSecondary,
                                                modifier = Modifier
                                                    .clip(RoundedCornerShape(percent = 50))
                                                    .background(
                                                        if (on) Color(0xFFFFEEDC)
                                                        else DoukColors.surfaceMuted
                                                    )
                                                    .clickable {
                                                        DoukPrefs.setFilterCategory(name, cat)
                                                        categoryTick += 1
                                                    }
                                                    .padding(horizontal = 12.dp, vertical = 7.dp)
                                            )
                                        }
                                        repeat(3 - rowCats.size) {
                                            Spacer(modifier = Modifier.weight(1f))
                                        }
                                    }
                                    Spacer(modifier = Modifier.height(8.dp))
                                }
                            }
                        }
                        Spacer(modifier = Modifier.height(10.dp))
                    }
                }
                Spacer(modifier = Modifier.height(30.dp))
            }
            "resources" -> SettingsSubPage(title = "资源", onBack = back) {
                // 不再内置 LUT：资源页只读取用户自己导入的文件。
                LaunchedEffect(Unit) {
                    lutCount = DoukPrefs.importedResources(context).size
                    lutBytes = DoukPrefs.dirSize(DoukPrefs.lutDir(context))
                    filterFiles = DoukPrefs.importedResources(context).map { it.name }
                    categoryTick += 1
                }
                val files = remember(lutCount, categoryTick) { DoukPrefs.importedResources(context) }
                val tick = categoryTick
                Text(
                    "导入",
                    style = DoukType.section,
                    color = DoukColors.textSecondary
                )
                Spacer(modifier = Modifier.height(10.dp))
                // 一个按钮：既支持多选，也能直接选 ZIP，解包后按扩展名自动归类
                SheetPrimaryButton(
                    if (resourceImporting) "正在导入…" else "导入 LUT / 滤镜 / 压缩包"
                ) {
                    if (!resourceImporting) resourceImportLauncher.launch(arrayOf("*/*"))
                }
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    "提示：含灵活颜色（Flexible Color）的优化校准文件仅建议用相机内存卡导入机身，才能完整保留；通过 App 导入机身只有曲线近似，效果会有损失。",
                    fontSize = 11.sp,
                    lineHeight = 17.sp,
                    color = Color(0xFFC77A1E)
                )
                Spacer(modifier = Modifier.height(20.dp))
                if (files.isEmpty()) {
                    SettingCard {
                        Text(
                            "还没有导入任何 LUT 或滤镜。",
                            fontSize = 13.sp,
                            color = DoukColors.textTertiary,
                            modifier = Modifier.padding(16.dp)
                        )
                    }
                } else {
                    val luts = files.filter { DoukPrefs.resourceKind(it.name) == "LUT" }
                    val looks = files.filter { DoukPrefs.resourceKind(it.name) == "滤镜" }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        PcPill("LUT · ${luts.size}", active = resourceTab == "LUT") { resourceTab = "LUT" }
                        PcPill("滤镜 · ${looks.size}", active = resourceTab == "滤镜") { resourceTab = "滤镜" }
                    }
                    Spacer(modifier = Modifier.height(12.dp))
                    if (resourceTab == "LUT") {
                        ResourceGroup(
                            title = "LUT 文件",
                            files = luts,
                            tick = tick,
                            onDelete = { f ->
                                f.delete()
                                refreshResourceState()
                            },
                            onRename = { f ->
                                renameTarget = f
                                renameText = f.nameWithoutExtension
                            }
                        )
                    } else {
                        ResourceGroup(
                            title = "滤镜文件",
                            files = looks,
                            tick = tick,
                            onDelete = { f ->
                                f.delete()
                                refreshResourceState()
                            },
                            onRename = { f ->
                                renameTarget = f
                                renameText = f.nameWithoutExtension
                            }
                        )
                    }
                }
                Spacer(modifier = Modifier.height(30.dp))

                // 资源重命名：只改主文件名，扩展名保持不变；分类/适用范围跟着文件一起迁移。
                renameTarget?.let { oldFile ->
                    DoukAlertDialog(
                        onDismissRequest = { renameTarget = null },
                        title = { Text("重命名") },
                        text = {
                            Column {
                                OutlinedTextField(
                                    value = renameText,
                                    onValueChange = { renameText = it },
                                    singleLine = true,
                                    label = { Text("文件名") }
                                )
                                Spacer(modifier = Modifier.height(8.dp))
                                Text(
                                    if (oldFile.extension.isBlank()) "文件没有扩展名"
                                    else "扩展名 .${oldFile.extension} 保持不变",
                                    fontSize = 12.sp,
                                    color = DoukColors.textSecondary
                                )
                            }
                        },
                        confirmButton = {
                            TextButton(onClick = {
                                val base = renameText.trim()
                                val ext = oldFile.extension
                                if (base.isBlank()) {
                                    Toast.makeText(context, "文件名不能为空", Toast.LENGTH_SHORT).show()
                                    return@TextButton
                                }
                                if (base.any { it in "/\\:*?\"<>|" } || base == "." || base == "..") {
                                    Toast.makeText(context, "文件名不能包含路径符号", Toast.LENGTH_SHORT).show()
                                    return@TextButton
                                }
                                val newName = if (ext.isBlank()) base else "$base.$ext"
                                if (newName == oldFile.name) {
                                    renameTarget = null
                                    return@TextButton
                                }
                                val dst = File(oldFile.parentFile, newName)
                                if (dst.exists()) {
                                    Toast.makeText(context, "已经有同名文件：$newName", Toast.LENGTH_LONG).show()
                                    return@TextButton
                                }
                                val renamed = runCatching {
                                    if (oldFile.renameTo(dst)) {
                                        true
                                    } else {
                                        oldFile.copyTo(dst, overwrite = false)
                                        oldFile.delete()
                                    }
                                }.onFailure { e ->
                                    DoukLog.e("Resources", "RENAME_FAIL", "old" to oldFile.name,
                                        "new" to newName, "error" to (e.message ?: e::class.java.simpleName))
                                }.getOrDefault(false)
                                if (!renamed) {
                                    Toast.makeText(context, "重命名失败：文件可能正被占用", Toast.LENGTH_LONG).show()
                                    return@TextButton
                                }
                                DoukLog.i("Resources", "RENAME_OK", "old" to oldFile.name, "new" to newName)
                                DoukPrefs.renameResourceMetadata(oldFile.name, newName)
                                lutCount = DoukPrefs.importedResources(context).size
                                lutBytes = DoukPrefs.dirSize(DoukPrefs.lutDir(context))
                                filterFiles = DoukPrefs.importedResources(context).map { it.name }
                                categoryTick += 1
                                renameTarget = null
                                Toast.makeText(context, "已重命名为 $newName", Toast.LENGTH_SHORT).show()
                            }) { Text("保存", color = DoukColors.accent) }
                        },
                        dismissButton = {
                            TextButton(onClick = { renameTarget = null }) { Text("取消") }
                        }
                    )
                }
            }

            // ===== GPS 数据导入 =====
            "gps" -> GpsPanel(ble = state.ble, vm = state.vm, onBack = back)

            // ===== 储存 =====
            "storage" -> SettingsSubPage(title = "储存", onBack = back) {
                val photoBytes = DoukPrefs.dirSize(File(context.filesDir, "nikon-photo-inbox"))
                SettingCard {
                    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                        StorageLine("应用内图片", DoukPrefs.readableSize(photoBytes))
                        StorageLine("LUT 与滤镜", DoukPrefs.readableSize(lutBytes))
                        StorageLine("合计", DoukPrefs.readableSize(photoBytes + lutBytes))
                    }
                }
                Spacer(modifier = Modifier.height(16.dp))
                SheetPrimaryButton("导出预设") { showPresetExport = true }
                Spacer(modifier = Modifier.height(10.dp))
                SettingCard {
                    SettingRow(
                        "导入预设",
                        "从另一台设备导出的 .zip 预设包还原设置和 LUT；只覆盖文件里包含的分组",
                        "选择文件"
                    ) {
                        presetImportLauncher.launch(
                            arrayOf("application/zip", "application/json", "text/plain", "application/octet-stream")
                        )
                    }
                }
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    "预设包会带上已导入的 LUT(.cube) 与滤镜(.xmp) 原文件，换一台手机导入即可一起还原；" +
                        "不包含照片和视频。导出时可以逐组勾选，也可以全选。",
                    fontSize = 12.sp,
                    color = DoukColors.textSecondary,
                    lineHeight = 18.sp
                )
                Spacer(modifier = Modifier.height(30.dp))
            }

            // ===== 外观设置（悬浮 Douk 栏已按要求去掉） =====
            "appearance" -> SettingsSubPage(title = "外观设置", onBack = back) {
                SettingCard {
                    SettingSwitchRow("高级材质", "卡片磨砂玻璃 + 底栏真实模糊", glass) {
                        glass = it
                        DoukPrefs.glassEffect = it
                        DoukColors.applyGlass(it)
                    }
                    SettingDivider()
                    SettingRow(
                        "深色模式",
                        "跟随系统、常亮或常暗",
                        darkMode
                    ) {
                        pick = ValuePick("深色模式", listOf("跟随系统", "浅色", "深色"), darkMode) { v ->
                            darkMode = v
                            DoukPrefs.darkMode = v
                            DoukColors.applyDark(
                                when (v) {
                                    "深色" -> true
                                    "浅色" -> false
                                    else -> android.content.res.Configuration.UI_MODE_NIGHT_YES ==
                                        (context.resources.configuration.uiMode and
                                            android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                                }
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(18.dp))
                SectionTitle("App 主题色")
                SettingCard {
                    DoukAccentPresets.forEachIndexed { index, name ->
                        if (index > 0) SettingDivider()
                        val active = name == themeColor
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    themeColor = name
                                    DoukPrefs.themeColor = name
                                    DoukColors.applyAccent(name)
                                }
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(18.dp)
                                    .clip(CircleShape)
                                    .background(accentOf(name))
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Text(
                                name,
                                fontSize = 14.sp,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (active) DoukColors.accent else DoukColors.textPrimary,
                                modifier = Modifier.weight(1f)
                            )
                            if (active) {
                                Icon(
                                    Icons.Rounded.Check,
                                    contentDescription = null,
                                    tint = DoukColors.accent,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }
                    SettingDivider()
                    Column(modifier = Modifier.fillMaxWidth()) {
                        var customHue by remember { mutableIntStateOf(DoukPrefs.customAccentHue) }
                        val customActive = themeColor == "自定义"
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    themeColor = "自定义"
                                    DoukPrefs.themeColor = "自定义"
                                    DoukColors.applyAccentHue(customHue)
                                }
                                .padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(18.dp)
                                    .clip(CircleShape)
                                    .background(accentFromHue(customHue))
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Text(
                                "自定义",
                                fontSize = 14.sp,
                                fontWeight = if (customActive) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (customActive) DoukColors.accent else DoukColors.textPrimary,
                                modifier = Modifier.weight(1f)
                            )
                            Text("${customHue}°", fontSize = 12.sp, color = DoukColors.textSecondary)
                            if (customActive) {
                                Spacer(modifier = Modifier.width(6.dp))
                                Icon(
                                    Icons.Rounded.Check,
                                    contentDescription = null,
                                    tint = DoukColors.accent,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                        if (customActive) {
                            Column(modifier = Modifier.padding(horizontal = 16.dp).padding(bottom = 14.dp)) {
                                Slider(
                                    value = customHue.toFloat(),
                                    onValueChange = {
                                        customHue = it.roundToInt()
                                        DoukPrefs.customAccentHue = customHue
                                        DoukColors.applyAccentHue(customHue)
                                    },
                                    valueRange = 0f..360f,
                                    colors = SliderDefaults.colors(
                                        thumbColor = accentFromHue(customHue),
                                        activeTrackColor = accentFromHue(customHue),
                                        inactiveTrackColor = accentFromHue(customHue).copy(alpha = 0.18f)
                                    )
                                )
                                Text(
                                    "拖动色相，全站按钮与选中态实时跟着变；饱和度与亮度已固定，避免文字看不清。",
                                    fontSize = 11.sp,
                                    color = DoukColors.textTertiary,
                                    lineHeight = 16.sp
                                )
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(30.dp))
            }

            // ===== 语言 =====
            "language" -> SettingsSubPage(title = "语言 / Language", onBack = back) {
                SettingCard {
                    listOf("跟随系统", "中文", "English").forEachIndexed { index, name ->
                        if (index > 0) SettingDivider()
                        val active = name == language
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    if (language != name) {
                                        language = name
                                        DoukPrefs.language = name
                                        DoukPrefs.languageFollowSystem = name == "跟随系统"
                                        Toast.makeText(
                                            context,
                                            if (name == "跟随系统") "语言改为跟随系统，下次启动生效" else "语言改为 $name，下次启动生效",
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                }
                                .padding(horizontal = 16.dp, vertical = 15.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                name,
                                fontSize = 14.sp,
                                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (active) DoukColors.accent else DoukColors.textPrimary,
                                modifier = Modifier.weight(1f)
                            )
                            if (active) {
                                Icon(
                                    Icons.Rounded.Check,
                                    contentDescription = null,
                                    tint = DoukColors.accent,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    "语言改动在下次启动应用时生效，界面里的相机参数名保持原厂写法。",
                    fontSize = 12.sp,
                    color = DoukColors.textTertiary
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    "Language changes take effect the next time you open the app.",
                    fontSize = 12.sp,
                    color = DoukColors.textTertiary
                )
                Spacer(modifier = Modifier.height(30.dp))
            }

            // ===== 控制面板参数排序：拍摄 / 视频分开 =====
            "sort" -> SettingsSubPage(title = "参数排列顺序", onBack = back, scrollable = false) {
                var sortMode by remember { mutableStateOf(CaptureMode.STILL) }
                var draggingKey by remember { mutableStateOf<String?>(null) }
                var dragOffset by remember { mutableStateOf(0f) }
                val listState = rememberLazyListState()
                val density = LocalDensity.current
                val rowHeightPx = with(density) { 54.dp.toPx() }
                val order = state.paramOrderFor(sortMode)

                LaunchedEffect(sortMode) {
                    draggingKey = null
                    dragOffset = 0f
                    listState.scrollToItem(0)
                }

                Text(
                    "拍摄和视频各一套顺序，互不影响。长按左侧拖动排序；右侧开关关掉后，该功能不在控制页显示。卡片分组可单独改名、拆分功能。",
                    fontSize = 12.sp,
                    color = DoukColors.textSecondary
                )
                Spacer(modifier = Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SortModePill("拍摄", sortMode == CaptureMode.STILL) {
                        sortMode = CaptureMode.STILL
                    }
                    SortModePill("视频", sortMode == CaptureMode.VIDEO) {
                        sortMode = CaptureMode.VIDEO
                    }
                }
                Spacer(modifier = Modifier.height(12.dp))
                SettingCard {
                    SettingRow(
                        "卡片分组",
                        if (sortMode == CaptureMode.VIDEO) {
                            state.paramGroupsFor(CaptureMode.VIDEO).joinToString(" / ") { it.name }
                        } else {
                            state.paramGroupsFor(CaptureMode.STILL).joinToString(" / ") { it.name }
                        },
                        null
                    ) {
                        groupMode = sortMode
                        subPage = "groups"
                    }
                }
                Spacer(modifier = Modifier.height(12.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .clip(DoukShapes.cardSmall)
                        .doukFlatSurface(DoukShapes.cardSmall)
                ) {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(top = 4.dp, bottom = 130.dp)
                    ) {
                        itemsIndexed(
                            order,
                            key = { _, key -> key },
                            contentType = { _, _ -> "param-row" }
                        ) { index, key ->
                            val param = state.cameraParams.firstOrNull { it.key == key }
                            val label = param?.label ?: key
                            val hidden = state.isParamHidden(key)
                            val dragging = draggingKey == key
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(54.dp)
                                    .zIndex(if (dragging) 1f else 0f)
                                    .graphicsLayer { translationY = if (dragging) dragOffset else 0f }
                                    .background(if (dragging) DoukColors.surface else Color.Transparent)
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .padding(start = 14.dp, end = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    // 只有左侧把手和文字区域参与长按拖动，右侧开关仍可正常点按
                                    Row(
                                        modifier = Modifier
                                            .weight(1f)
                                            .fillMaxHeight()
                                            .pointerInput(sortMode) {
                                                detectDragGesturesAfterLongPress(
                                                    onDragStart = {
                                                        draggingKey = key
                                                        dragOffset = 0f
                                                    },
                                                    onDrag = { change, amount ->
                                                        change.consume()
                                                        dragOffset += amount.y
                                                        val from = order.indexOf(key)
                                                        val step = (dragOffset / rowHeightPx).roundToInt()
                                                        if (from >= 0 && step != 0) {
                                                            val to = (from + step).coerceIn(0, order.lastIndex)
                                                            if (to != from) {
                                                                val moved = order.removeAt(from)
                                                                order.add(to, moved)
                                                                dragOffset -= (to - from) * rowHeightPx
                                                                state.persistParamOrder(sortMode)
                                                            }
                                                        }
                                                    },
                                                    onDragEnd = {
                                                        draggingKey = null
                                                        dragOffset = 0f
                                                    },
                                                    onDragCancel = {
                                                        draggingKey = null
                                                        dragOffset = 0f
                                                    }
                                                )
                                            },
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(
                                            Icons.Rounded.DragHandle,
                                            contentDescription = "长按拖动排序",
                                            tint = DoukColors.textTertiary,
                                            modifier = Modifier.size(20.dp)
                                        )
                                        Spacer(modifier = Modifier.width(10.dp))
                                        Text(
                                            label,
                                            fontSize = 14.sp,
                                            color = if (hidden) DoukColors.textTertiary else DoukColors.textPrimary
                                        )
                                    }
                                    Text(
                                        if (hidden) "隐藏" else "显示",
                                        fontSize = 11.sp,
                                        color = if (hidden) DoukColors.textTertiary else DoukColors.textSecondary
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Switch(
                                        checked = !hidden,
                                        onCheckedChange = { state.setParamVisible(key, it) },
                                        colors = SwitchDefaults.colors(
                                            checkedThumbColor = Color.White,
                                            checkedTrackColor = DoukColors.accent,
                                            uncheckedThumbColor = DoukColors.textTertiary,
                                            uncheckedTrackColor = DoukColors.surfaceMuted
                                        )
                                    )
                                }
                                if (index < order.lastIndex) {
                                    Box(
                                        modifier = Modifier
                                            .align(Alignment.BottomCenter)
                                            .fillMaxWidth()
                                            .padding(start = 44.dp)
                                            .height(1.dp)
                                            .background(DoukColors.divider)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // ===== 参数卡片分组：卡片列表 =====
            "groups" -> SettingsSubPage(title = "卡片分组", onBack = back) {
                Text(
                    "控制页会按这里的卡片名称逐张显示。点一张卡可以改名，并把功能勾进这张卡；一个功能只会出现在一张卡里。",
                    fontSize = 12.sp,
                    color = DoukColors.textSecondary
                )
                Spacer(modifier = Modifier.height(14.dp))
                val groups = state.paramGroupsFor(groupMode)
                groups.forEach { group ->
                    SettingCard {
                        SettingRow(
                            group.name,
                            "${group.keys.size} 项 · 点击编辑名称和功能",
                            null
                        ) {
                            editingGroupId = group.id
                            subPage = "groupedit"
                        }
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                }
                Spacer(modifier = Modifier.height(6.dp))
                SheetPrimaryButton("新建一张卡片") {
                    state.addParamGroup(groupMode)
                }
                Spacer(modifier = Modifier.height(30.dp))
            }

            // ===== 参数卡片分组：单卡改名 / 选功能 =====
            "groupedit" -> SettingsSubPage(title = "编辑卡片", onBack = { subPage = "groups" }) {
                val group = state.paramGroupsFor(groupMode)
                    .firstOrNull { it.id == editingGroupId }
                if (group == null) {
                    Text("这张卡片已不存在。", fontSize = 13.sp, color = DoukColors.textSecondary)
                } else {
                    var nameDraft by remember(group.id, group.name) { mutableStateOf(group.name) }
                    OutlinedTextField(
                        value = nameDraft,
                        onValueChange = { nameDraft = it },
                        singleLine = true,
                        label = { Text("卡片名称") },
                        modifier = Modifier.fillMaxWidth(),
                        shape = DoukShapes.cardSmall
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        TextButton(
                            onClick = {
                                state.renameParamGroup(groupMode, group.id, nameDraft)
                            },
                            enabled = nameDraft.isNotBlank() && nameDraft != group.name
                        ) {
                            Text("保存名称", fontSize = 13.sp)
                        }
                        if (state.paramGroupsFor(groupMode).size > 1) {
                            TextButton(
                                onClick = {
                                    state.removeParamGroup(groupMode, group.id)
                                    editingGroupId = null
                                    subPage = "groups"
                                }
                            ) {
                                Text("删除这张卡片", fontSize = 13.sp, color = DoukColors.danger)
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        "勾选放进「${group.name}」的功能；取消勾选会从这张卡移除。已被别的卡勾走的功能会显示为未选中。",
                        fontSize = 12.sp,
                        color = DoukColors.textSecondary
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    SettingCard {
                        val params = state.paramOrderFor(groupMode).mapNotNull { k ->
                            state.cameraParams.firstOrNull { it.key == k }
                        }
                        params.forEachIndexed { index, param ->
                            if (index > 0) SettingDivider()
                            SettingSwitchRow(
                                param.label,
                                if (param.key in group.keys) "在这张卡里" else "不在本卡",
                                param.key in group.keys
                            ) { checked ->
                                state.setParamInGroup(groupMode, group.id, param.key, checked)
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(30.dp))
                }
            }

            // ===== 已连接过的设备（整屏页） =====
            "known" -> SettingsSubPage(title = "已连接过的设备", onBack = back) {
                known = DoukPrefs.knownDevices()
                if (known.isEmpty()) {
                    Text(
                        "还没有连接记录。连上一次相机后会自动记在这里。",
                        fontSize = 13.sp,
                        color = DoukColors.textSecondary
                    )
                }
                SettingCard {
                    known.forEachIndexed { index, device ->
                        if (index > 0) SettingDivider()
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 16.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    device.model,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = DoukColors.textPrimary
                                )
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(device.ip, fontSize = 11.sp, color = DoukColors.textSecondary)
                            }
                            TextButton(onClick = {
                                state.connectMode = ConnectMode.WIFI_STA
                                state.connectDirect(context, device.ip)
                                subPage = null
                            }) { Text("连接", fontSize = 12.sp) }
                            TextButton(onClick = {
                                DoukPrefs.forgetDevice(device.ip)
                                known = DoukPrefs.knownDevices()
                            }) { Text("删除", fontSize = 12.sp, color = DoukColors.textSecondary) }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(30.dp))
            }

            // ===== 蓝牙 GPS（整屏页） =====
            "ble" -> SettingsSubPage(title = "蓝牙", onBack = back) {
                bleKnown = DoukPrefs.bleDevices()
                bleDefault = DoukPrefs.bleDefaultName
                SettingCard {
                    SettingSwitchRow(
                        "显示蓝牙 GPS 卡片",
                        "设备页蓝牙区显示 GPS 推送；关掉后仍可从其他入口推送",
                        showBleGpsCard
                    ) {
                        showBleGpsCard = it
                        DoukPrefs.showBleGpsCard = it
                        state.showBleGpsCard = it
                    }
                    SettingDivider()
                    SettingSwitchRow(
                        "显示蓝牙遥控卡片",
                        "设备页蓝牙区显示快门/录像遥控；关掉后只是不显示卡片，不影响已连接的遥控",
                        showBleRemoteCard
                    ) {
                        showBleRemoteCard = it
                        DoukPrefs.showBleRemoteCard = it
                        state.showBleRemoteCard = it
                    }
                }
                Spacer(modifier = Modifier.height(18.dp))
                Text("连接过的设备", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = DoukColors.textPrimary)
                Spacer(modifier = Modifier.height(8.dp))
                if (bleKnown.isEmpty()) {
                    SettingCard {
                        Text(
                            "还没有蓝牙连接记录。",
                            fontSize = 12.sp,
                            color = DoukColors.textSecondary,
                            modifier = Modifier.padding(16.dp)
                        )
                    }
                } else {
                    SettingCard {
                        bleKnown.forEachIndexed { index, dev ->
                            if (index > 0) SettingDivider()
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 16.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        dev.name + if (dev.name == bleDefault) "（默认）" else "",
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = DoukColors.textPrimary
                                    )
                                    Text(dev.address, fontSize = 11.sp, color = DoukColors.textSecondary)
                                }
                                TextButton(onClick = {
                                    bleDefault = dev.name
                                    DoukPrefs.bleDefaultName = dev.name
                                }) { Text(if (dev.name == bleDefault) "已默认" else "设为默认", fontSize = 12.sp) }
                                TextButton(onClick = {
                                    state.ble.startScan(autoConnect = true)
                                    subPage = null
                                }) { Text("连接", fontSize = 12.sp) }
                                TextButton(onClick = {
                                    DoukPrefs.forgetBleDevice(dev.name)
                                    bleKnown = DoukPrefs.bleDevices()
                                    bleDefault = DoukPrefs.bleDefaultName
                                }) { Text("删除", fontSize = 12.sp, color = DoukColors.textSecondary) }
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(30.dp))
            }
        }
    } else {
    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = DoukSpace.page, end = DoukSpace.sm, top = DoukSpace.sm, bottom = DoukSpace.sm),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "设置",
                style = DoukType.h1,
                color = DoukColors.textPrimary,
                modifier = Modifier.weight(1f)
            )
            IconButton(onClick = { showAbout = true }) {
                Icon(
                    Icons.Rounded.Info,
                    contentDescription = "关于连镜",
                    tint = DoukColors.textSecondary
                )
            }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(settingsScroll)
                .padding(horizontal = 20.dp)
        ) {
            // ========== 设备 ==========
            SectionTitle("设备")
            SettingCard {
                SettingSwitchRow(
                    title = "自动连接",
                    subtitle = "打开后自动连接已经匹配的相机",
                    checked = autoConnect,
                    onCheckedChange = {
                        autoConnect = it
                        DoukPrefs.autoConnectKnown = it
                    }
                )
                SettingDivider()
                SettingSwitchRow(
                    title = "省电模式",
                    subtitle = "打开后减少应用发送频率",
                    checked = state.powerSaveMode,
                    onCheckedChange = { state.updatePowerSaveMode(it) }
                )
                SettingDivider()
                SettingRow(
                    title = "已连设备",
                    subtitle = if (known.isEmpty()) "暂无连接记录" else "共 ${known.size} 台，可连接或删除",
                    onClick = {
                        known = DoukPrefs.knownDevices()
                        subPage = "known"
                    }
                )
                SettingDivider()
                SettingSwitchRow(
                    title = "添加入口",
                    subtitle = "设备页是否显示添加按钮",
                    checked = showAddButton,
                    onCheckedChange = {
                        showAddButton = it
                        DoukPrefs.showAddDeviceButton = it
                        state.showAddDeviceButton = it
                    }
                )
                SettingDivider()
                SettingRow(
                    title = "蓝牙记录",
                    subtitle = buildString {
                        append(if (bleKnown.isEmpty()) "暂无蓝牙记录" else "连接过 ${bleKnown.size} 台")
                        if (bleDefault.isNotBlank()) append(" · 默认 $bleDefault")
                    },
                    onClick = {
                        bleKnown = DoukPrefs.bleDevices()
                        bleDefault = DoukPrefs.bleDefaultName
                        subPage = "ble"
                    }
                )
            }

            Spacer(modifier = Modifier.height(18.dp))
            SectionTitle("下载")
            SettingCard {
                SettingRow(
                    title = "自动下载",
                    subtitle = "新照片自动回传手机",
                    value = if (autoDl) "已开启" else "已关闭"
                ) { downloadPage = "auto" }
                SettingDivider()
                SettingRow(
                    title = "保护文件",
                    subtitle = "导入相机里保护的文件",
                    value = if (lockedOnly) "已开启" else "已关闭"
                ) { downloadPage = "locked" }
                SettingDivider()
                SettingRow(
                    title = "下载格式",
                    subtitle = "在图库选择保存的格式",
                    value = DoukPrefs.normalizedSaveFormat
                ) {
                    pick = ValuePick(
                        "下载格式",
                        DoukPrefs.saveFormatOptions,
                        DoukPrefs.normalizedSaveFormat
                    ) { v -> saveFormat = v; DoukPrefs.saveFormat = v }
                }
            }

            // ========== 相机风格（优化校准 / 云创） ==========
            Spacer(modifier = Modifier.height(18.dp))
            SectionTitle("相机风格")
            SettingCard {
                SettingRow(
                    title = "优化校准",
                    subtitle = "滤镜文件导入相机",
                    value = when {
                        !state.isConnected -> "需连接相机"
                        state.vm.picCtrlSlotInfos.isEmpty() -> "未读取"
                        state.vm.picCtrlSlotInfos.none { !it.empty } -> "C-1 ~ C-9 均为空"
                        else -> "已写入 ${state.vm.picCtrlSlotInfos.count { !it.empty }} 个"
                    }
                ) { subPage = "picctrl" }
            }

            // ========== 图库 ==========
            // 用户要求把「资源」「图像编辑」从通用移到这里，并增加图库默认打开来源
            Spacer(modifier = Modifier.height(18.dp))
            SectionTitle("图库")
            SettingCard {
                // 顺序：资源 → 相机预加载 → 图像编辑 → 默认打开 → 打开图库加载全部
                SettingRow(
                    "资源管理",
                    if (lutCount == 0) "LUT、滤镜与预设" else "已导入 $lutCount 个（${DoukPrefs.readableSize(lutBytes)}）",
                    null
                ) { subPage = "resources" }
                SettingDivider()
                SettingRow(
                    "导出格式",
                    "不选则每次询问",
                    DoukPrefs.defaultExportFormat.ifBlank { "每次选择" }
                ) {
                    pick = ValuePick(
                        "导出格式",
                        listOf("每次选择", "JPG", "PNG"),
                        DoukPrefs.defaultExportFormat.ifBlank { "每次选择" }
                    ) { v ->
                        DoukPrefs.defaultExportFormat = if (v == "每次选择") "" else v
                    }
                }
                SettingDivider()
                SettingRow(
                    "编辑格式",
                    "JPG+RAW 时编辑用哪种",
                    DoukPrefs.defaultEditFormat.ifBlank { "每次选择" }
                ) {
                    pick = ValuePick(
                        "编辑格式",
                        listOf("每次选择", "JPG", "HEIC", "RAW"),
                        DoukPrefs.defaultEditFormat.ifBlank { "每次选择" }
                    ) { v ->
                        DoukPrefs.defaultEditFormat = if (v == "每次选择") "" else v
                    }
                }
                SettingDivider()
                SettingRow("图像编辑", "导出质量与预览", null) {
                    subPage = "editor"
                }
                SettingDivider()
                SettingRow(
                    "默认打开",
                    "进图库先看哪一类",
                    galleryDefault
                ) {
                    pick = ValuePick(
                        "默认打开",
                        listOf("相机内", "应用内", "手机内"),
                        galleryDefault
                    ) { v ->
                        galleryDefault = v
                        DoukPrefs.galleryDefaultSource = v
                    }
                }
                SettingDivider()
                SettingSwitchRow(
                    title = "图库图片加载",
                    subtitle = if (galleryLoadAll) "已打开：进图库后继续加载全部照片"
                    else "关闭：只显示相机内最新一批缩略图",
                    checked = galleryLoadAll,
                    onCheckedChange = {
                        galleryLoadAll = it
                        DoukPrefs.galleryLoadAll = it
                    }
                )
                SettingDivider()
                SettingSwitchRow(
                    title = "加载相机原图",
                    subtitle = if (galleryOriginal) "点开相机照片直接加载原图"
                    else "打开后点开相机图片直接加载原图",
                    checked = galleryOriginal,
                    onCheckedChange = {
                        galleryOriginal = it
                        DoukPrefs.galleryShowOriginal = it
                    }
                )
            }

            // ========== 通用 ==========
            // 顺序按验收意见重排：资源 → GPS → 储存 → 拍摄后快速预览 → 设备页更换图片 → 外观 → 语言
            Spacer(modifier = Modifier.height(18.dp))
            SectionTitle("通用")
            SettingCard {
                SettingRow("GPS 定位", gpsSummary(DoukPrefs.gpsAttachImport, DoukPrefs.gpsAttachBle, DoukPrefs.gpsAttachCamera), null) {
                    subPage = "gps"
                }
                SettingDivider()
                SettingSwitchRow(
                    title = "快速预览",
                    subtitle = "拍完立刻显示相机最新一张",
                    checked = previewOnCapture,
                    onCheckedChange = {
                        previewOnCapture = it
                        DoukPrefs.capturePreview = it
                    }
                )
                SettingDivider()
                SettingRow("外观设置", "$themeColor · $darkMode", null) { subPage = "appearance" }
                SettingDivider()
                SettingRow("储存空间", "查看占用与预设", null) {
                    subPage = "storage"
                }
                SettingDivider()
                SettingRow(
                    title = "设备页封面",
                    subtitle = if (photoPath.isBlank()) "点按选择设备页封面" else "点按可更换或删除",
                    onClick = { showPhotoSheet = true }
                )
                SettingDivider()
                SettingRow(
                    title = "设置应用省电策略",
                    subtitle = "前后台服务不断联",
                    value = if (DoukBleKeepAliveService.isBatteryOptimizationIgnored(context)) "无限制" else "去设置"
                ) {
                    DoukBleKeepAliveService.requestIgnoreBatteryOptimizations(context)
                }
            }

            // 设备图片：点开这一行先给出「选择图片 / 删除图片」两个动作
            if (showPhotoSheet) {
                DoukAlertDialog(
                    onDismissRequest = { showPhotoSheet = false },
                    title = { Text("设备页封面") },
                    text = {
                        Column {
                            PhotoSheetAction("选择图片", DoukColors.accent) {
                                showPhotoSheet = false
                                photoPicker.launch("image/*")
                            }
                            if (photoPath.isNotBlank()) {
                                PhotoSheetAction("删除图片", DoukColors.danger) {
                                    showPhotoSheet = false
                                    showPhotoDelete = true
                                }
                            }
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = { showPhotoSheet = false }) { Text("取消") }
                    }
                )
            }

            // 删除设备页图片：二次确认后再清文件与偏好，设备页立即回到默认占位
            if (showPhotoDelete) {
                DoukAlertDialog(
                    onDismissRequest = { showPhotoDelete = false },
                    title = { Text("删除设备页封面") },
                    text = { Text("删除后设备页会回到默认占位图，之后仍可从相册重新选一张封面。") },
                    confirmButton = {
                        TextButton(onClick = {
                            showPhotoDelete = false
                            runCatching { File(context.filesDir, "camera-photo.jpg").delete() }
                            DoukPrefs.cameraPhotoPath = ""
                            photoPath = ""
                            state.photoVersion++
                            Toast.makeText(context, "已删除设备页封面", Toast.LENGTH_SHORT).show()
                        }) { Text("删除", color = DoukColors.danger) }
                    },
                    dismissButton = {
                        TextButton(onClick = { showPhotoDelete = false }) { Text("取消") }
                    }
                )
            }

            // ========== 控制面板 ==========
            Spacer(modifier = Modifier.height(18.dp))
            SectionTitle("控制")
            SettingCard {
                SettingRow(
                    title = "参数顺序",
                    subtitle = "长按拖动，可隐藏",
                    onClick = { subPage = "sort" }
                )
            }

            // ========== 关于：只留一个入口，点开才是里面的分类 ==========
            Spacer(modifier = Modifier.height(18.dp))
            SectionTitle("关于")
            SettingCard {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showAbout = true }
                        .padding(horizontal = 16.dp, vertical = 16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(52.dp)
                            .clip(RoundedCornerShape(13.dp)),
                        contentAlignment = Alignment.Center
                    ) {
                        Image(
                            // adaptive-icon 是 XML，Compose 的 painterResource 读不了，这里用导出的位图版
                            painter = painterResource(id = R.drawable.lenslink_app_icon),
                            contentDescription = "连镜",
                            modifier = Modifier.size(52.dp),
                            contentScale = ContentScale.Crop
                        )
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text("连镜", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = DoukColors.textPrimary)
                        Spacer(modifier = Modifier.height(3.dp))
                        Text("版本 $APP_VERSION", fontSize = 11.sp, color = DoukColors.textSecondary)
                    }
                    Icon(
                        Icons.Rounded.ChevronRight,
                        contentDescription = null,
                        tint = DoukColors.textTertiary,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }

            // 内容铺到屏幕最底部，滚动时会从透明胶囊下面穿过去；
            // 末尾留一块比胶囊更高的空白，滚到底时「关于」这张卡完整露在胶囊上方。
            Spacer(modifier = Modifier.height(124.dp))
        }
    }
}
}

private data class ChangelogEntry(val version: String, val lines: List<String>)

private val CHANGELOG_ENTRIES = listOf(
    ChangelogEntry(
        "1.3.37",
        listOf(
            "· 名称清理：设置页旧版目录说明不再显示内部旧名；协议来源改用中性表述。",
            "· 兼容：包名、PTP 身份与旧设置键不变，已有设备、配对记录与照片目录继续可用。",
        )
    ),
    ChangelogEntry(
        "1.3.36",
        listOf(
            "· 机型：ZR、Z5IIC 归入新 Z；D810/D850 加入单反能力表；旧 Z 的蓝牙 GPS 说明按相机热点/电脑会话修正。",
            "· 连接：旧 Z 在手机热点/本地 Wi‑Fi 明确走 Computer 受限会话；不再把正常的电脑受限会话误判成待配对。",
            "· 图库：电脑受限会话放行只读命令，可浏览/下载；删除、写入、拍摄与 GPS 仍会被拦截。",
            "· 通道：STA 不再一律写成手机热点，按本机热点实测区分手机热点与路由器局域网。",
            "· 蓝牙：Z8 的 Z8 / Z_8 广播名纳入扫描匹配。",
        )
    ),
    ChangelogEntry(
        "1.3.35",
        listOf(
            "· GPS：设置项改为「推送间隔」，并新增 1 分钟、2 分钟、3 分钟选项。",
            "· GPS：静止时按所选推送间隔写入，蓝牙与 Wi‑Fi PTP 共用；移动超过 30 米仍按 60 秒一包。",
        )
    ),
    ChangelogEntry(
        "1.3.34",
        listOf(
            "· 名称清理：英文桌面名改为 LensLink；新导出目录统一到 连镜，旧目录继续兼容读取。",
            "· 文案：协议来源说明改用中性表述，保留必要开源署名；包名与应用标识不变，保证覆盖升级。",
        )
    ),
    ChangelogEntry(
        "1.3.33",
        listOf(
            "· 省电：PTP GPS 去掉每包 0x9523 全零清除，只发真实 41 字节负载；0x201D 按参数错误处理，不再当作相机忙重试。",
            "· 省电：相机校时从每包拆出，连接后一次、之后每 30 分钟一次；GPS 改为移动超 30 米时 60 秒、静止时按设置至少 5 分钟。",
            "· 省电：蓝牙 GPS 静止且 5 分钟内已写过就跳过，位移满 30 米才立即写；熄屏定位降到 120 秒 / 100 米，断开立即停止定位。",
            "· 省电：Wi‑Fi 锁默认 FULL，取景与 PTP 原图/视频传输时才临时升级 LOW_LATENCY，退出立即降回。",
            "· 省电：前台服务不再整场持有并续期 WakeLock，改为握手、GPS 推送、传输时 60–120 秒短锁；电池优化白名单只在用户点「去设置」时申请。",
        )
    ),
    ChangelogEntry(
        "1.3.32",
        listOf(
            "· 连接：自动连接改为扫描到相机即自动匹配，不再要求先有历史设备；后台巡检同样可直连第一台可用相机。",
            "· 下载：自动下载按图片/视频格式与大小分别落盘，新拍一张回传一张；视频改为边下边写，支持仅保存视频缩略图。",
            "· 保护文件：锁定统一改称「保护」；可导入相机全部保护文件或仅连接后新增；开启「导入前询问」时只在确有文件时询问，同一台未断线相机只问一次。",
            "· 优化校准：不再常驻列出 C-1～C-9，点「导入预设 / 导入槽位 / 删除槽位」后才弹出槽位选择；移除「设为当前」和「从备份还原」。",
            "· 资源：去掉顶部说明，LUT 与滤镜拆成两个导入按钮，并分别校验文件后缀。",
            "· 图库：移除相机预读；「图库图片加载」关闭时只显示相机最新一批缩略图；新增「加载相机原图」，打开后点开相机照片即拉原图。",
            "· GPS：导入时为没有定位的照片补手机当前坐标，已有定位不覆盖；新增「导入时选择地点」，可在导入时确认或手动修改坐标。",
            "· 推送：删除蓝牙遥控与 Wi-Fi PTP 说明；蓝牙推送增加「立即推送一次」。",
            "· 界面：快速预览在实体快门后也显示最新一张；设备页封面移到通用卡片最后；语言设置移入关于页。",
            "· 关于：使用条款与开源许可改为分节条款式正文；图库查看器移除「细节查看 / 详情」入口。",
        )
    ),
    ChangelogEntry(
        "1.2.0",
        listOf(
            "· 连接：mDNS 首个服务出现后 400ms 收尾即返回；入网判定同时挂 DHCP 回调，不再等满超时；入网后 1 秒确认网络仍在，被系统收回时直接判失败。",
            "· 连接：加入相机热点前先检测本机「个人热点」，在跑就提前拦截并提示去关，不再白等一轮超时。",
            "· 连接：失败原因分「热点被系统收回 / 本机热点占用网卡 / 不在相机网段 / 端口未开放 / 握手无应答 / VPN 接管」，各带下一步动作。",
            "· 配对：InitFail 1 时可在诊断面板「换新身份并重新配对」，让机身重新弹一次配对确认。",
            "· 口令：相机热点密码用 Keystore 加密保存；修复每次冷启动被清空导致「无密码」超时的回归。",
            "· 界面：设备页胶囊去掉外描边，添加设备卡片未选中不再叠第二条边。",
        )
    ),
    ChangelogEntry(
        "1.1.29",
        listOf(
            "· 修复：相机热点口令每次冷启动都被清空。1.1.26 起口令以 Keystore 密文存在 camera_wifi_password（带 enc1: 前缀），而初始化里仍无条件写空串，等于每次启动都把密文抹掉 —— 表现就是连过之后重启应用，再连相机热点变成「无密码」，等 22 秒超时。现在只清明文，密文保留。",
            "· 连接：没有带密码加入失败时直接说「这次没有带密码，要填相机屏幕上的 8 位密码」，不再混在「等待入网超时」里让人猜。",
        )
    ),
    ChangelogEntry(
        "1.1.28",
        listOf(
            "· 连接：加入相机热点前先查本机「个人热点」是否还在跑（热点网卡不在系统网络列表里，靠这个特征识别，结果写进日志）。还在跑就直接拦住并提示去关，不再等系统给一次 DHCP 再收回。",
            "· 连接：失败文案新增「本机热点占用网卡」这一种，PTP 与预检两条路径都会点名是热点没关，不再统一说「手机不在相机网段」。",
            "· 界面：设备页顶部「蓝牙 / Wi-Fi|USB」胶囊去掉外描边，只留一层填充；「添加设备」里的连接方式卡片未选中时不再叠第二条边，避免卡片套卡片。",
        )
    ),
    ChangelogEntry(
        "1.1.27",
        listOf(
            "· 连接：相机热点入网后会再等 1 秒确认网络还在。平板自己开着「个人热点」时，系统会先给一次 DHCP 再把相机热点收回，以前这会被误判成「手机不在相机网段」；现在直接提示「入网 N 秒后被系统断开，请先关闭个人热点」。",
            "· 连接：失败文案按原因分开——热点被系统收回、手机确实不在相机网段、端口没开放三种情况不再共用一句话。",
            "· 配对：接口回 InitFail 1（相机不认当前身份）时，新增「换新身份并重新配对」，生成新 GUID 让机身重新弹一次配对确认；有旧日志仍可走「恢复配对身份」。",
        )
    ),
    ChangelogEntry(
        "1.1.26",
        listOf(
            "· 安全：相机热点口令改回本机记忆，但用系统 Keystore 的 AES‑GCM 加密后落盘，密钥不可导出、不进备份；1.1.25 及以前留下的明文在首次读取时自动迁移成密文，不用重输。",
            "· 连接：mDNS 发现改成「首个服务出现后再等 400ms 收尾」就返回，不再白等满 1.2–1.6 秒窗口；多个服务并发解析，连接前探测整体快了 0.5–1.5 秒。",
            "· 连接：热点入网总预算从最坏 56 秒收到 22 秒（WPA2）+ 16 秒（WPA3 补试）；DHCP 比 onAvailable 晚回来时，链路属性一更新就继续，不再干等到超时。",
            "· 连接：PTP/IP 命令与事件通道开启 TCP keepalive，相机休眠或路由器 NAT 超时后会尽早暴露死连接，交给重连逻辑处理，减少「显示在线但发指令没回」。",
        )
    ),
    ChangelogEntry(
        "1.1.25",
        listOf(
            "· 隐私：GPS 设置新增「在线高程补海拔」开关，关闭后只用本机定位、气压计与本地缓存；权限说明与条款补充麦克风、在线高程的用途口径。",
            "· 安全：FTP 数据通道在接收前校验来源地址，不属于已授权客户端则拒绝；相机热点口令不再写入本机存储，只记住 SSID，旧版残留口令一并清除。",
            "· 稳定性：日志统一收口到运行日志文件，去掉堆栈直接打印；音频/视频输入缓冲区空值补安全回退；PTP/IP 单包分配上限收紧；相机热点 SSID 识别只认 NIKON 前缀。",
            "· 清理：移除废弃的旧 HDR 视图，去掉冗余 SDK 版本判断与陈旧构建注释。",
        )
    ),
    ChangelogEntry(
        "1.1.24",
        listOf(
            "· 撤销「Wi‑Fi 会话期间继续用蓝牙推 GPS」：相机进入「连接至智能设备」后，机身蓝牙不再作为可靠链路，连上 Wi‑Fi 就把蓝牙扫描停掉；GPS 推送只在设备页的「蓝牙」模式下进行。",
            "· 海拔补齐（保留）：本次 fix → 20 分钟内 GPS 海拔 → 气压计（用 GPS 海拔标定海平面气压）→ 在线高程（按经纬度查地面高程，1.5 公里内复用）→ 最近的 GPS fix，设备页显示这一包海拔来源。",
        )
    ),
    ChangelogEntry(
        "1.1.23",
        listOf(
            "· 添加设备：Wi‑Fi AP 直连下方新增「搜索相机设备」与「连接相机热点（备用）」两个入口，热点入口从设备页挪过来。",
            "· 设备页：蓝牙 / Wi‑Fi|USB 胶囊单独占一行，与相机照片块隔开 16dp；照片卡片与胶囊不再是一整块。",
            "· 连接：相机热点弹窗改为四角 24dp 圆角，不再像从底部切出来的一块。",
            "· 海拔：网络定位不带高度时，有气压计的机器用气压计补（用 GPS 海拔反推海平面气压标定），没气压计的机器按经纬度查一次在线高程，缓存 1.5 公里；设备页显示这一包海拔的来源（本次 / 缓存 / 气压计 / 在线高程 / GPS 最近）。",
            "· 稳定性：修掉 API 34 及以下清理 HDR 缓存时的 removeFirst() 崩溃隐患；Wi‑Fi 扫描和麦克风采集补上显式权限检查，lint 已清零。",
        )
    ),
    ChangelogEntry(
        "1.1.22",
        listOf(
            "· Live 图：播放层改为 TextureView + MediaPlayer，首帧上屏后才淡入，长按瞬间不再黑一下；不再「挖空」画面。",
            "· 设备页：蓝牙与 Wi‑Fi|USB 拆成两枚独立胶囊，中间留 10dp，不再粘在一起。",
            "· 连接：相机热点名称可直接从「当前 Wi‑Fi」或附近 Wi‑Fi 列表点选，减少手输；列表会标出相机热点并支持重新扫描。",
        )
    ),
    ChangelogEntry(
        "1.1.21",
        listOf(
            "· Live 图：长按改在原图位置上直接播放，不再另开全屏窗口，播完/轻点回到原图，画面不再黑一下再跳回来；播放期间横滑与缩放暂停响应。",
            "· 设备页：蓝牙 / Wi‑Fi|USB 胶囊挪到相机照片卡片顶部正中。",
            "· 连接：新增应用内直接加入相机热点（WifiNetworkSpecifier），记住 SSID/密码，断开连接时自动释放这条无外网网络。",
            "· 连接：端口探测并发加入当前网段低号地址、192.168.122/125 段与网关，并与 mDNS（_ptpip/_ptp）同时跑，机身公布的地址优先。",
            "· 连接：按机型代际调整探测窗口与握手前等待（一代 1.2s/900ms、二代 0.9s/600ms、三代 0.6s/350ms），失败提示按代际给排查步骤。",
            "· 蓝牙：配对身份按机身分别保存，一台手机连多台机身不再互相覆盖 device/nonce。",
        )
    ),
    ChangelogEntry(
        "1.1.20",
        listOf(
            "· 设备页：蓝牙 / Wi‑Fi|USB 的切换从「再点一次设备」的浮层挪到相机照片右上角的小胶囊，点一下即切，页面不再被浮层压住。",
            "· 连接：梳理 AP / STA / USB / 蓝牙四条链路的接入策略，保留自动探测与看门狗重连，去掉和设备切换无关的底部弹层。"
        )
    ),
    ChangelogEntry(
        "1.1.19",
        listOf(
            "· 编辑器：调色整条链路改到 GPU（曝光/亮度/对比/高光/阴影/色温色调/饱和度/自然饱和度/曲线/HSL/褪色/黑白，以及降噪/锐化/清晰度/颗粒），45MP 导出不再堆几百 MB 的 IntArray。",
            "· HDR：预览光晕（bloom）改在 GPU 上做阈值遮罩 + 可分离模糊，亮部外溢更平滑，拖动调节不再掉帧。",
            "· 监视：新增「峰值对焦」开关，用屏幕空间梯度在 GPU 上描品红边缘，与伪色互斥。",
            "· 图库：应用图库改成增量索引（记录 mtime/大小/宽高），再次进入只补新照片，不再全量重读每张图尺寸。",
            "· 连接：新增 Wi‑Fi 网络回调，掉线立刻提示并触发重连，不用等轮询超时。"
        )
    ),
    ChangelogEntry(
        "1.1.18",
        listOf(
            "· 连接：事件通道断开后会用原会话号自动重建，不再只能退回每 2 秒的轮询兜底，回传恢复即时通知。",
            "· 图库：缩略图缓存改为真 LRU（按最近查看淘汰），容量随设备内存自适应；每格独立刷新，滚动时不再整屏重组。",
            "· 定位：写入照片时补 GPSDateStamp/GPSTimeStamp/海拔（按 UTC），缺少时间戳的定位不再被看图软件判为无效；媒体库图片改为原地写，40MP 原图不再整包搬三遍；新增 HEIC/HEIF 写入。",
            "· 监视：直方图跨像素取样，计算量降到原来的 1/4；直方图数据按内容比较，不再每 150ms 强制刷新面板。",
            "· 取景：位图双缓冲复用，长时间监看的 GC 抖动和内存峰值明显下降。",
            "· 构建：Kotlin 2.1 + Compose Compiler 插件，compileSdk 升到 35，移除 metadata 版本跳过与编译器扩展的旧补丁。"
        )
    ),
    ChangelogEntry(
        "1.1.5",
        listOf(
            "· 更换 Release 签名证书：已安装旧版的用户需先卸载再安装 1.1.5，直接覆盖会提示应用未安装。",
            "· 「关于」新增开源许可页，列出 LibRaw、Compose、Coil、Telephoto、OkHttp 等组件与许可证原文链接。",
            "· 使用条款补充 LibRaw 源码获取地址。"
        )
    ),
    ChangelogEntry(
        "1.1.4",
        listOf(
            "· 优化尼康 Z6II / Z7II 等机型的相机热点（AP）连接成功率：首次握手失败会自动重建网络路由与 socket 再试一次，不必手动点重连。",
            "· 主机注册（配对）不再要求相机处于「仅公布少量命令」的受限态，只要机身公布 0x952B 就能发起；提交确认前会等满 8.5 秒，避免相机还在落库档案时回绝。",
            "· 相机端公布的 0x952B / 0x935A 配对流程与 0x9435/0x90C2 接管流程保持独立，AP 模式仍不碰这两个命令。"
        )
    ),
    ChangelogEntry(
        "1.1.3",
        listOf(
            "· 相机网络选择更严格：排除 VPN / 代理网络（要求 Wi‑Fi 且带 NOT_VPN），避免把包送进 tun 网卡后相机收不到。",
            "· VPN 存在时，进程默认网络在「建 socket → 握手」整段保持指向相机热点，握手结束立即恢复，不再只覆盖建链瞬间。",
            "· 相机热点（AP）模式探测次数由 4 次降到最多 3 次，探测后冷却由 400ms 延长到 1.2 秒，减少占用机身唯一的 PTP 客户端槽。",
            "· 连接失败日志补充出口地址、VPN 状态与绑定结果，便于判断是选路、端口还是握手层。"
        )
    ),
    ChangelogEntry(
        "1.1.2",
        listOf(
            "· 修复开着 VPN / 代理 / 双网加速时连相机热点失败：连接包会从虚拟网卡（如 172.17.x.x）发出，现强制把 PTP 连接钉在相机 Wi‑Fi 上。",
            "· 检测到 VPN 接管网络时提前提示，连接失败时直接显示真实出口地址。"
        )
    ),
    ChangelogEntry(
        "1.1.1",
        listOf(
            "· 优化尼康 Z6II / Z7II 等二代机型的相机热点（AP）连接成功率：自动识别相机热点网段，预检失败自动重试，探测后留出冷却再发起握手。",
            "· AP 模式不再扫描整个网段，避免相机热点被并发连接压断。",
            "· 连接后的参数刷新频率下调，减少相机 Wi‑Fi 指示灯闪动与整机电量消耗。",
            "· 修复局域网模式误标为「手机热点」的问题，设备页按真实拓扑显示「相机热点」或「局域网」。",
            "· 添加设备页右上角新增「连接教程」，连接步骤与失败排查集中到弹窗里。",
            "· 清理静态检查告警，日志统一走 Timber 桥接，行为不变。"
        )
    ),
    ChangelogEntry(
        "1.1.0",
        listOf(
            "· 新增持久化传输中心：回传、导入任务在切页与切后台后继续执行。",
            "· 图库支持 RAW + JPG 合并显示、Live 图长按播放与 40MP 图片预览。",
            "· 编辑器新增 HDR 直出与 LUT 滤镜链路，支持视频片段转 Live 图。",
            "· 蓝牙遥控、定位写入与保活重连完善。"
        )
    ),
    ChangelogEntry(
        "1.0.0",
        listOf(
            "· 连镜第一个正式版本。",
            "· 应用名、安装包与保存目录统一为「连镜」；旧版应用目录里的照片仍会在图库显示。",
            "· 预设格式升级为 lianjing-preset-v1，旧版 lenslink-preset-v1 预设仍可直接导入。",
            "· 看图页修复底部黑边、状态栏透底和 HDR 翻页闪帧；HDR 高光做了肩部压缩，减少过曝。",
            "· 内置 LUT 已全部移除，只使用用户自行导入的 LUT。",
            "· 增加 RAW 原始数据解码（LibRaw 0.23），支持尼康 Z50II 高效率★ NEF。",
            "· 补齐非官方声明与第三方组件说明。"
        )
    ),
    ChangelogEntry(
        "0.2.6",
        listOf(
            "· 移除内置的 5 个第三方 LUT，改为用户自行导入，应用不再随包分发任何 LUT。",
            "· 导出水印去掉 NIKON 字样，复古铭牌模板改用「连镜」。",
            "· 应用名统一为「连镜」，安装包改用拼音命名。",
            "· 补齐第三方组件声明，并在 README 与应用内增加非官方、无关联声明。"
        )
    ),
    ChangelogEntry(
        "0.1.0",
        listOf(
            "· 修复已知 bug。"
        )
    ),
    ChangelogEntry(
        "0.0.145",
        listOf(
            "· Douk 栏加一圈玻璃反光白边：左上角与右下角最亮（0.95 白），沿两条边往中间淡下去，不再是均匀卡片框。",
            "· 底栏顶部加一层极淡的白色吃光，浅色页面里也能看出玻璃的厚度。"
        )
    ),
    ChangelogEntry(
        "0.0.144",
        listOf(
            "· Douk 栏改回全透明：去掉 95% 白底和折光描边，不再看成压在页面上的一张卡片。",
            "· 外观设置里的「底栏模糊度」恢复真实模糊，0–20dp 拖动即时生效，滚到栏下面的照片会被高斯模糊。",
            "· 所有页面内容铺到屏幕最底部，底部收尾间距比胶囊更高，滚到最底时最后一块内容完整越过 Douk 栏。"
        )
    ),
    ChangelogEntry(
        "0.0.143",
        listOf(
            "· 进监视默认不接管相机：机身屏幕继续显示画面，不再弹「已连接至智能设备」；相机参数里新增「接管相机」按钮，需要时再切。",
            "· 取消 6 秒保活心跳，不再把相机屏幕反复点亮；相机按自己的节能设置休眠。",
            "· 点画面改为真正的「点哪对哪」：下发 ChangeAfArea 到对应传感器坐标并驱动一次对焦。",
            "· 工具箱划出后双击画面即可收起，点画面对焦不再有双击等待。",
            "· 内置 5 个尼康 N-Log 转 Rec709 LUT（含 RED 系列），首启写入资源页，监看/图库滤镜直接用。",
            "· 图片详情新增 EXIF 参数段：快门、光圈、ISO、焦距、曝光补偿、测光、白平衡、闪光灯、色彩空间等。",
            "· 滤镜缩略图改为每个滤镜单独渲染，条上直接显示套完滤镜的效果。"
        )
    ),
    ChangelogEntry(
        "0.0.142",
        listOf(
            "· 图库底部不再留出一大片空白，照片网格直接铺到悬浮底栏上方。",
            "· 相机上给照片设为保护后，不打开设置页也会在几秒内自动下载（取景时不打断取景）。",
            "· 「相机内全部」导入前先比对手机上已有的文件，以前下过的保护照片不会再重复下载。"
        )
    ),
    ChangelogEntry(
        "0.0.141",
        listOf(
            "· 保护文件自动导入默认改为「相机内全部」，相机里已经锁好的照片连接后就会补齐。",
            "· 已导入过的保护照片跨会话自动跳过，不会每次连接重复下载。",
            "· 自动下载与保护文件都保存到应用图库目录，拍完即在图库可见。"
        )
    ),
    ChangelogEntry(
        "0.0.140",
        listOf(
            "· 修复自动下载：保存位置「应用相册」现在真正写进应用图库目录，拍完的照片立刻出现在图库。",
            "· 修复下载保护文件：连接后自动导入保护照片，任何页面都会弹导入确认。",
            "· 自动导入改为持续巡检，机身里新设为保护的照片会自动补导入。",
            "· 旧版下载到 LutCameraPro 目录的照片也会在图库显示。"
        )
    ),
    ChangelogEntry(
        "0.0.139",
        listOf(
            "· 应用内图库同一张 JPG/RAW 合并为一格，角标同时显示两种格式。",
            "· 修复多选照片删除失败的问题，配对文件会一起删除。",
            "· 导入 JPG 时写入手机当前定位；无缓存定位时会短时请求一次新鲜定位。",
            "· 控制页拍摄卡片下移，贴近底部导航栏上方。"
        )
    ),
    ChangelogEntry(
        "0.0.138",
        listOf(
            "· 监看右栏新增「相机控制」按钮，取景中也能调参数；画质胶囊直接显示当前屏幕画质。",
            "· 底部 Douk 栏不再压住图库、设置和二级页内容，最后一行都能完整看到。",
            "· 相机拨盘或机身菜单改参数后，App 每 2.5 秒同步一次快门、光圈、ISO、曝光补偿、测光、白平衡和对焦。",
            "· 更新日志只显示当前版本及之后的版本，不再堆历史旧版。",
            "· 精简设置页功能说明，保留一句能看懂的重点。"
        )
    ),
    ChangelogEntry(
        "0.0.128",
        listOf(
            "· 监看画面缩到左右栏之间，右栏功能一行一个，快门不被遮挡。",
            "· 自动下载重启后恢复回传；保护文件支持全部导入；图库支持双指缩放。",
            "· 设置精简，语言页补英文，移除自启动权限入口。"
        )
    )
)

private fun versionParts(version: String): List<Int> =
    version.split('.').map { it.toIntOrNull() ?: 0 }

private fun compareVersion(a: String, b: String): Int {
    val max = maxOf(versionParts(a).size, versionParts(b).size)
    val pa = versionParts(a) + List(max) { 0 }
    val pb = versionParts(b) + List(max) { 0 }
    for (i in 0 until max) {
        if (pa[i] != pb[i]) return pa[i].compareTo(pb[i])
    }
    return 0
}

/** 只显示当前安装版本及之后版本的更新日志，旧版本不再往前堆。 */
private fun changelogFor(current: String): List<String> {
    val visible = CHANGELOG_ENTRIES.filter { compareVersion(it.version, current) >= 0 }
    if (visible.isEmpty()) return listOf("当前版本 $current", "", "暂无更新日志。")
    return buildList {
        add("当前版本 $current")
        add("")
        visible.forEach { entry ->
            add("版本 ${entry.version}")
            addAll(entry.lines)
            add("")
        }
    }
}

/** 「开源许可」页正文：满足 CDDL / Apache-2.0 / BSD 的署名与源码可获取要求。完整清单见仓库 THIRD_PARTY_NOTICES.md */
private val OPEN_SOURCE_LINES = listOf(
    "开源组件与许可声明",
    "生效日期：2026 年 12 月 1 日",
    "",
    "一、声明范围",
    "连镜（下称「本应用」）在开发、构建与运行过程中使用了下列开源软件。相关著作权、专利权、商标权及其他权益归各组件权利人所有。本页用于说明署名、许可证与源码获取方式，不修改、不替代任何许可证条款；如本页与许可证原文存在冲突，以许可证原文为准。",
    "",
    "二、RAW 解码与构建组件",
    "1. LibRaw 0.23.0 Snapshot202611：本应用选择 CDDL-1.0 许可，以源码形式随工程编译。你也可以按 LGPL-2.1 的条款使用该组件。",
    "  源码获取：https://github.com/4647luo/lianjing/tree/main/app/src/main/cpp/libraw",
    "  许可证原文：同目录 LICENSE.CDDL、LICENSE.LGPL 与 COPYRIGHT。",
    "2. LibRaw-CMake：BSD-3-Clause，用于把 LibRaw 接入 CMake 构建；源码位于 app/src/main/cpp/libraw-cmake。",
    "",
    "三、Android、界面与图像组件",
    "1. AndroidX Core KTX、Lifecycle、Activity Compose、Navigation Compose、ExifInterface、DocumentFile、Jetpack Compose（BOM 2026.09.00）：Apache-2.0。",
    "2. Coil 2.6.0、Telephoto 0.13.0、Haze 2.1.0、Backdrop 2.0.1（Kyant0/AndroidLiquidGlass）、Material Icons Extended：Apache-2.0；均以 Gradle 依赖方式引用，未修改其源码。",
    "",
    "四、网络与基础组件",
    "OkHttp 4.12.0、Gson 2.10.1、Timber 5.0.1、xLog 1.11.0、ACRA 5.11.4：Apache-2.0，以 Gradle 依赖方式引用。",
    "",
    "五、许可证文本",
    "Apache-2.0：https://www.apache.org/licenses/LICENSE-2.0",
    "BSD-3-Clause：app/src/main/cpp/libraw-cmake/LICENSE",
    "CDDL-1.0 与 LGPL-2.1：app/src/main/cpp/libraw/LICENSE.CDDL、LICENSE.LGPL",
    "",
    "六、无担保声明",
    "上述开源组件均按「现状」提供，其权利人不对适用性、可销售性、无中断或不侵权作出明示或默示担保。本应用同样不对因使用这些组件而产生的间接损失承担责任。",
    "",
    "七、商标与第三方标识",
    "Nikon、Nikon Z、NIKKOR 等名称与标识归尼康株式会社及其权利人所有。本应用仅在说明兼容相机型号时提及这些名称，与尼康株式会社不存在任何关联、隶属、授权、赞助或背书关系。界面中的相机照片由用户自行设置，不属于尼康官方素材。",
    "",
    "八、完整清单与联系方式",
    "逐项组件、版本与许可证判定见仓库根目录 THIRD_PARTY_NOTICES.md：",
    "https://github.com/4647luo/lianjing/blob/main/THIRD_PARTY_NOTICES.md",
    "如对署名或许可证有疑问，可通过「反馈与建议」或发送邮件至 $FEEDBACK_MAIL 联系我们。",
    ""
)

private val TERMS_LINES = listOf(
    "连镜使用条款",
    "生效日期：2026 年 12 月 1 日",
    "",
    "一、条款适用",
    "本条款是你与连镜项目（下称「我们」）之间关于「连镜」应用（下称「本应用」）的完整约定。安装、启动或继续使用本应用，即表示你已阅读并同意本条款。如果你不同意其中任何内容，请停止使用并卸载本应用。",
    "",
    "二、服务说明",
    "1. 本应用是一款非官方的第三方相机工具，用于连接尼康相机，提供图片回传、参数控制、实时取景、优化校准与定位写入等功能。",
    "2. 本应用免费提供，不含付费功能、广告或应用内购买。我们可能根据设备兼容性与使用反馈调整、增加或停止部分功能。",
    "3. 本应用与尼康株式会社不存在关联、授权、赞助或背书关系。相机型号、固件与协议兼容性以实际连接结果为准。",
    "",
    "三、使用许可与限制",
    "1. 我们授予你一项个人的、非独占的、不可转让的许可，用于在你自己拥有或有权控制的设备上安装和使用本应用。",
    "2. 你不得对本应用进行反向工程、反编译、修改、出租、转售，或以本应用名义从事任何违法、侵权或误导性活动，但法律法规或开源许可证明确允许的除外。",
    "3. 应用内展示的商标、界面设计与文档归各自权利人所有；未经书面许可，不得用于暗示官方认可或授权。",
    "",
    "四、相机与设备要求",
    "1. 本应用通过 PTP/IP（15740 端口）、USB PTP 或蓝牙与相机通信。相机需处于「连接至智能设备」「连接至计算机」等对应模式，连接才可能建立。",
    "2. 不同机型、固件支持的命令集与属性不同。首次连接可能需要机身授权，部分参数可能只读或不可用，这属于相机固件行为。",
    "3. 同一时间通常只能有一个客户端连接相机。如相机已被官方应用或其他设备占用，请先断开后再试。",
    "4. 无线连接质量受相机热点、路由器、手机天线与现场电磁环境影响。连接中断、画面卡顿或传输变慢不必然代表应用故障。",
    "",
    "五、用户内容与隐私",
    "1. 我们不会收集、上传或出售你的照片、相机序列号、位置信息、通讯录或使用记录，也不包含统计埋点与第三方广告 SDK。",
    "2. 回传图片、导入的 LUT/滤镜、运行日志与设置项保存在本机应用私有目录；卸载应用时会一并删除。请自行保留相机存储卡中的原始文件。",
    "3. 只有你主动点击「反馈与建议」时，应用才会调用系统邮件客户端，由你确认收件人、附件与正文后发送。应用不会在后台自行发送信息。",
    "4. 定位权限仅用于把坐标写入照片或推送给相机；关闭相关开关后，应用不再获取位置。已有定位的照片默认保留原坐标，不覆盖。",
    "5. 当 GPS 与气压计均无法提供海拔时，应用可按经纬度查询公开高程服务补海拔。该行为可在 GPS 设置中关闭，关闭后仅使用本机定位、气压计与本地缓存。",
    "",
    "六、照片、文件与使用规范",
    "1. 回传、浏览与删除操作可能直接作用于相机存储卡或手机本地文件。删除相机内文件通常不可恢复，请操作前自行确认。",
    "2. 相机断电、存储卡拔出、无线中断或固件异常可能造成传输不完整。我们不对任何一次传输的完整性作保证。",
    "3. 你应确保拍摄、传输与分享的内容不侵犯他人肖像权、著作权、隐私权或其他合法权益，并遵守所在地法律法规。",
    "4. 重要拍摄任务前，建议先做一次小批量回传测试，并保留相机内的原始素材作为备份。",
    "",
    "七、第三方组件",
    "本应用包含按开源许可证授权的第三方组件，具体清单、许可证与源码获取方式见「开源许可」。开源组件按「现状」提供，其权利人不对适用性、无中断性或无错误作出担保。",
    "",
    "八、免责声明",
    "1. 本应用按「现状」和「可用」状态提供。在适用法律允许的最大范围内，我们不对特定用途适用性、无中断运行、无错误或不侵权作出明示或默示担保。",
    "2. 因设备故障、网络异常、操作失误、固件差异、存储卡损坏或不可抗力导致的拍摄延误、数据丢失、设备损坏或其他损失，我们不承担责任。",
    "3. 请勿在需要高度可靠性的场合（如商业交付、新闻现场、医疗或安全关键场景）将本应用作为唯一的数据通路。",
    "",
    "九、责任限制",
    "在适用法律允许的最大范围内，我们对因使用或无法使用本应用产生的间接损失、附带损失、惩罚性损失或利润损失不承担责任。若相关法律不允许排除上述责任，我们的责任以你为使用本应用实际支付的金额为限；本应用免费提供时为人民币 0 元。",
    "",
    "十、终止",
    "你可以随时停止使用并卸载本应用。如你违反本条款或法律法规，我们可停止提供更新或支持。终止不影响终止前已产生的权利义务，也不影响开源许可证赋予你的权利。",
    "",
    "十一、条款更新",
    "我们可能随功能、法规或安全要求更新本条款，更新后的版本会在应用内展示并标注生效日期。更新后继续使用本应用，视为你接受更新后的条款；如不接受，请停止使用。",
    "",
    "十二、适用法律与联系",
    "本条款的解释与适用遵循中华人民共和国法律，不考虑冲突法规则。若某一条款被认定为无效或不可执行，不影响其余条款的效力。如对本条款有疑问，可通过「反馈与建议」或发送邮件至 $FEEDBACK_MAIL 联系我们。"
)

/** 关于类二级页共用的正文列表：统一放进一张高级材质卡，不再让文字直接铺在背景上 */
@Composable
private fun InfoLines(lines: List<String>) {
    SettingCard {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            lines.forEach { line ->
                if (line.isBlank()) {
                    Spacer(modifier = Modifier.height(4.dp))
                } else {
                    val heading = line.startsWith("版本 ") ||
                        line.startsWith("生效日期") ||
                        line == "连镜使用条款" ||
                        line == "开源组件与许可声明" ||
                        (line.length <= 28 && line.contains('、') &&
                            line.substringBefore('、').all { it in "一二三四五六七八九十" })
                    Text(
                        line,
                        fontSize = if (heading) 14.sp else 13.sp,
                        fontWeight = if (heading) FontWeight.SemiBold else FontWeight.Normal,
                        color = if (heading) DoukColors.textPrimary else DoukColors.textSecondary,
                        lineHeight = if (heading) 21.sp else 20.sp
                    )
                }
            }
        }
    }
}

private fun gpsSummary(import: Boolean, ble: Boolean, ptp: Boolean): String {
    val on = buildList {
        if (import) add("导入时补充")
        if (ble) add("蓝牙推送")
        if (ptp) add("Wi‑Fi PTP 推送")
    }
    return on.joinToString(" / ").ifBlank { "蓝牙推送" }
}

private fun accentOf(name: String): Color = when (name) {
    "青蓝" -> Color(0xFF2E8BF0)
    "松绿" -> Color(0xFF12A87B)
    "玫粉" -> Color(0xFFE8386D)
    "紫晶" -> Color(0xFF7A5AF0)
    "珊瑚红" -> Color(0xFFFF5A5F)
    "柠檬黄" -> Color(0xFFE6A400)
    "海盐蓝" -> Color(0xFF4C7DFF)
    "薄荷青" -> Color(0xFF12B5B0)
    "石墨灰" -> Color(0xFF5B6472)
    "自定义" -> accentFromHue(DoukPrefs.customAccentHue)
    else -> Color(0xFFFF6900)
}

internal data class ResourceImportResult(
    val imported: Int = 0,
    val filtered: Int = 0,
    val failed: Int = 0,
    val flexible: Int = 0
)

private val RESOURCE_EXTS = setOf("cube", "3dl", "look", "np3", "ncp", "np2")
private const val RESOURCE_MAX_BYTES = 64L * 1024 * 1024

/** 一次处理多选：普通文件直接落盘，ZIP 解包后逐个按扩展名归类；同名文件自动加序号，不覆盖旧的。 */
internal fun importResourceUris(context: Context, uris: List<Uri>): ResourceImportResult {
    val dir = DoukPrefs.lutDir(context)
    var imported = 0
    var filtered = 0
    var failed = 0
    var flexible = 0

    fun deliver(name: String, bytes: ByteArray) {
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext !in RESOURCE_EXTS) {
            filtered++
            return
        }
        val safeName = name.substringAfterLast('/').substringAfterLast('\\')
        if (safeName.isBlank()) {
            filtered++
            return
        }
        val dst = uniqueResourceFile(dir, safeName)
        runCatching { dst.outputStream().use { it.write(bytes) } }
            .onSuccess {
                imported++
                if (ext in setOf("np3", "ncp", "np2") &&
                    runCatching { PictureControlCodec.isFlexibleColor(bytes) }.getOrDefault(false)
                ) {
                    flexible++
                }
            }
            .onFailure { failed++ }
    }

    fun copyUri(uri: Uri, name: String) {
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext !in RESOURCE_EXTS) {
            filtered++
            return
        }
        val dst = uniqueResourceFile(dir, name)
        val ok = runCatching {
            context.contentResolver.openInputStream(uri)?.use { input ->
                dst.outputStream().use { output ->
                    val buf = ByteArray(8192)
                    var total = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        total += n
                        if (total > RESOURCE_MAX_BYTES) error("文件超过 64MB")
                        output.write(buf, 0, n)
                    }
                }
            } ?: error("读不到文件")
        }.isSuccess
        if (ok) {
            imported++
            if (ext in setOf("np3", "ncp", "np2") &&
                runCatching { PictureControlCodec.isFlexibleColor(dst.readBytes()) }.getOrDefault(false)
            ) {
                flexible++
            }
        } else {
            failed++
        }
    }

    uris.forEach { uri ->
        // content:// 走 DISPLAY_NAME；file:// 或取不到时退回 URI 末段，避免丢原文件名。
        val uriLeaf = uri.lastPathSegment
            ?.substringAfterLast('/')
            ?.takeIf { it.contains('.') }
        val rawName = displayName(context, uri) ?: uriLeaf
            ?: "resource-${System.currentTimeMillis()}"
        val declaredExt = rawName.substringAfterLast('.', "").lowercase()
        // 分享进来的 URI 常常没有扩展名（聊天软件、文件管理器），按文件头补判。
        val sniffedExt = if (declaredExt in RESOURCE_EXTS) null else sniffResourceExt(context, uri)
        val ext = if (declaredExt in RESOURCE_EXTS) declaredExt else (sniffedExt ?: declaredExt)
        val name = if (declaredExt in RESOURCE_EXTS) {
            rawName
        } else {
            rawName.substringBeforeLast('.', rawName) + ".$ext"
        }
        if (ext == "zip") {
            runCatching {
                context.contentResolver.openInputStream(uri)?.use { raw ->
                    ZipInputStream(raw).use { zip ->
                        while (true) {
                            val entry = zip.nextEntry ?: break
                            if (entry.isDirectory) continue
                            val entryName = entry.name.substringAfterLast('/').substringAfterLast('\\')
                            if (entryName.isBlank() || entryName.startsWith(".") ||
                                entry.name.contains("__MACOSX")
                            ) {
                                continue
                            }
                            val entryExt = entryName.substringAfterLast('.', "").lowercase()
                            if (entryExt !in RESOURCE_EXTS) {
                                filtered++
                                continue
                            }
                            val out = ByteArrayOutputStream()
                            val buf = ByteArray(8192)
                            var total = 0L
                            while (true) {
                                val n = zip.read(buf)
                                if (n <= 0) break
                                total += n
                                if (total > RESOURCE_MAX_BYTES) error("压缩包内文件超过 64MB")
                                out.write(buf, 0, n)
                            }
                            deliver(entryName, out.toByteArray())
                        }
                    }
                } ?: error("读不到压缩包")
            }.onFailure { failed++ }
        } else {
            copyUri(uri, name)
        }
    }
    return ResourceImportResult(imported, filtered, failed, flexible)
}

/** 只做“导入前体检”：找出资源库里已经存在的同名文件，不做任何写入。
 *
 * 支持普通文件、无扩展名分享文件与 ZIP 内的条目；同名只按完整文件名判断，
 * 已有「名称 (2).np3」但根名不存在时不算冲突。
 */
internal fun resourceDuplicateNames(context: Context, uris: List<Uri>): List<String> {
    val dir = DoukPrefs.lutDir(context)
    val hits = LinkedHashSet<String>()

    fun check(name: String) {
        val safeName = name.substringAfterLast('/').substringAfterLast('\\')
        if (safeName.isBlank()) return
        val ext = safeName.substringAfterLast('.', "").lowercase()
        if (ext !in RESOURCE_EXTS) return
        if (File(dir, safeName).exists()) hits += safeName
    }

    uris.forEach { uri ->
        val uriLeaf = uri.lastPathSegment
            ?.substringAfterLast('/')
            ?.takeIf { it.contains('.') }
        val rawName = displayName(context, uri) ?: uriLeaf
            ?: "resource-${System.currentTimeMillis()}"
        val declaredExt = rawName.substringAfterLast('.', "").lowercase()
        val ext = if (declaredExt in RESOURCE_EXTS || declaredExt == "zip") declaredExt
        else sniffResourceExt(context, uri) ?: declaredExt
        if (ext == "zip") {
            runCatching {
                context.contentResolver.openInputStream(uri)?.use { raw ->
                    ZipInputStream(raw).use { zip ->
                        while (true) {
                            val entry = zip.nextEntry ?: break
                            if (entry.isDirectory) continue
                            val entryName = entry.name.substringAfterLast('/').substringAfterLast('\\')
                            if (entryName.isBlank() || entryName.startsWith(".") ||
                                entry.name.contains("__MACOSX")
                            ) {
                                continue
                            }
                            check(entryName)
                        }
                    }
                }
            }
        } else {
            val name = if (declaredExt in RESOURCE_EXTS) rawName
            else rawName.substringBeforeLast('.', rawName) + ".$ext"
            check(name)
        }
    }
    return hits.toList()
}

private fun uniqueResourceFile(dir: File, name: String): File {
    val base = name.substringBeforeLast('.', name)
    val ext = name.substringAfterLast('.', "")
    var candidate = File(dir, name)
    var index = 2
    while (candidate.exists()) {
        candidate = File(dir, if (ext.isBlank()) "$base ($index)" else "$base ($index).$ext")
        index++
    }
    return candidate
}

private fun displayName(context: Context, uri: Uri): String? =
    context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) {
            val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (index >= 0) cursor.getString(index) else null
        } else null
    }

/**
 * 分享 URI 没有扩展名时，用文件头猜类型。
 * 尼康 NP2/NP3/NCP 都以 ASCII "NCP" 开头，ZIP 是 "PK"，cube 常见 "LUT_3D_SIZE"。
 */
private fun sniffResourceExt(context: Context, uri: Uri): String? = runCatching {
    context.contentResolver.openInputStream(uri)?.use { input ->
        val head = ByteArray(12)
        val n = input.read(head)
        if (n >= 3 && head[0].toInt() == 'N'.code && head[1].toInt() == 'C'.code &&
            head[2].toInt() == 'P'.code
        ) {
            "np3"
        } else if (n >= 2 && head[0].toInt() == 'P'.code && head[1].toInt() == 'K'.code) {
            "zip"
        } else if (n >= 4 && head[0].toInt() == 'L'.code && head[1].toInt() == 'U'.code &&
            head[2].toInt() == 'T'.code
        ) {
            "cube"
        } else {
            null
        }
    }
}.getOrNull()

/** 反馈邮件标题：把问题摘要塞进标题，部分邮件客户端不预填正文时也能一眼看到问题。 */
private fun feedbackSubject(issue: String): String {
    val brief = issue.replace(Regex("\\s+"), " ").trim().take(28)
    return if (brief.isBlank()) "连镜 反馈（$APP_VERSION）" else "连镜 反馈（$APP_VERSION）｜$brief"
}

/** 反馈邮件正文：自动识别信息放前面，下面是用户填的具体问题/建议与复现步骤。 */
private fun feedbackBody(issue: String, meta: DoukDiagnostics.Meta): String = buildString {
    appendLine("版本：$APP_VERSION")
    appendLine("相机机型：${meta.cameraModel.ifBlank { "未连接相机 / 未识别到型号" }}")
    appendLine("手机机型：${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}")
    appendLine("Android：${android.os.Build.VERSION.RELEASE} (SDK ${android.os.Build.VERSION.SDK_INT})")
    appendLine("连接方式：${meta.connectionMode.ifBlank { "未连接" }}")
    if (meta.protocolLabel.isNotBlank()) appendLine("协议档案：${meta.protocolLabel}")
    appendLine()
    appendLine("【具体问题｜建议】")
    appendLine(issue.trim().ifBlank { "（未填写）" })
    appendLine()
    appendLine("【复现步骤】")
    appendLine("1. ")
    appendLine("2. ")
    appendLine("3. ")
    appendLine()
    appendLine("【期望结果】")
    appendLine()
    appendLine("【补充说明】")
    appendLine("（是否必现、出错时间点；有截图可以一起附上）")
}

/** 反馈：拉邮件客户端，正文预填自动识别的设备信息与用户填写的问题描述 */
private fun sendFeedback(context: Context, issue: String, meta: DoukDiagnostics.Meta) {
    val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:")).apply {
        putExtra(Intent.EXTRA_EMAIL, arrayOf(FEEDBACK_MAIL))
        putExtra(Intent.EXTRA_SUBJECT, feedbackSubject(issue))
        putExtra(Intent.EXTRA_TEXT, feedbackBody(issue, meta))
    }
    runCatching { context.startActivity(intent) }.onFailure {
        Toast.makeText(context, "没有找到邮件客户端，可手动发到 $FEEDBACK_MAIL", Toast.LENGTH_LONG).show()
    }
}

/** 反馈时自动带上的现场信息；没有连接相机时相机型号留空，由文案显示「未识别」。 */
private fun diagnosticMeta(state: DoukState): DoukDiagnostics.Meta {
    val usbOnly = state.usbConnected && !state.vm.isConnected
    val camera = state.profile.model.takeIf { it != "—" && it.isNotBlank() }.orEmpty()
    val connection = when {
        state.vm.isConnected && state.usbConnected -> "Wi‑Fi + USB"
        state.vm.isConnected -> state.wifiModeLabel
        state.usbConnected -> "USB PTP"
        state.connectMode == ConnectMode.BLUETOOTH -> "蓝牙（未建立 PTP）"
        state.connectMode == ConnectMode.USB_PTP -> "USB PTP（未连接）"
        state.connectMode == ConnectMode.WIFI_AP -> "Wi‑Fi · 相机热点（未连接）"
        else -> "Wi‑Fi · 局域网（未连接）"
    }
    val protocol = if (usbOnly) state.usb.ptp.protocol.value else state.vm.ptpClient.protocol.value
    // 断开后协议会复位成 GENERIC，未连接时不展示，避免把默认兜底误写成现场协议
    val protocolLabel = when {
        !state.vm.isConnected && !state.usbConnected -> ""
        protocol.isGeneric -> "通用 PTP（${protocol.id}）"
        else -> "${protocol.label}（${protocol.id}）"
    }
    return DoukDiagnostics.Meta(
        cameraModel = camera,
        connectionMode = connection,
        protocolLabel = protocolLabel
    )
}

/** 下载二级页里的一行「选项」：点开弹出单选，选完立刻落盘 */
/** GPS 二级选项：推送间隔 / 定位精度都用整屏选择页，不用弹窗 */
private data class GpsChoice(
    val title: String,
    val subtitle: String,
    val current: String,
    val options: List<String>,
    val onPick: (String) -> Unit
)

private fun accuracyName(mode: String): String = when (mode) {
    "high" -> "高精度"
    "low" -> "低功耗"
    else -> "均衡"
}

/** GPS：导入附带、蓝牙 GEO、Wi‑Fi/PTP 三条路径共用一套定位与间隔设置。 */
@Composable
private fun GpsPanel(
    ble: com.lutcamera.lutcamerapro.network.nikon.ble.BleGpsClient,
    vm: com.lutcamera.lutcamerapro.ui.screens.connect.nikon.NikonViewModel,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val blePhase by ble.phase.collectAsState()
    val sp = remember { context.getSharedPreferences("douk_nikon_ble", Context.MODE_PRIVATE) }
    var importAttach by remember { mutableStateOf(DoukPrefs.gpsAttachImport) }
    var choosePlace by remember { mutableStateOf(DoukPrefs.gpsChoosePlaceOnImport) }
    var bleAttach by remember { mutableStateOf(DoukPrefs.gpsAttachBle) }
    var ptpAttach by remember { mutableStateOf(DoukPrefs.gpsAttachCamera) }
    var ptpSyncTime by remember { mutableStateOf(DoukPrefs.gpsPtpSyncTime) }
    val masterOn = true
    var interval by remember {
        mutableStateOf(DoukPrefs.gpsPushIntervalMinutes.coerceIn(1, 60))
    }
    var accuracy by remember { mutableStateOf(ble.locationAccuracy.value) }
    var syncTime by remember { mutableStateOf(ble.syncTime.value) }
    var pick by remember { mutableStateOf<GpsChoice?>(null) }
    val ptpStatus = vm.ptpGpsStatus
    val ptpLastPushText = if (ptpStatus.lastPushAt > 0L) {
        java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA)
            .format(java.util.Date(ptpStatus.lastPushAt))
    } else "还没有成功推送"
    val ptpAccuracyText = if (ptpStatus.lastAccuracyM > 0f) {
        String.format(java.util.Locale.US, "±%.0f m", ptpStatus.lastAccuracyM)
    } else "—"
    val ptpAltitudeText = ptpStatus.lastAltitudeM?.let { alt ->
        val src = ptpStatus.lastAltitudeSource.takeIf { it.isNotBlank() }
        String.format(java.util.Locale.US, "%.0f m", alt) + if (src != null) "（$src）" else ""
    } ?: "—"
    val ptpClockText = when {
        !ptpSyncTime -> "未开启"
        ptpStatus.lastPushAt <= 0L -> "—"
        ptpStatus.lastClockCode == 0 -> "—"
        ptpStatus.lastClockCode == 0x2001 -> "已校准"
        ptpStatus.lastClockCode == 0x2019 -> "相机忙，下次补校"
        ptpStatus.lastClockCode == 0x201D -> "参数无效，未写入"
        else -> "失败（0x${"%04X".format(ptpStatus.lastClockCode)}）"
    }

    var locationGranted by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED ||
                ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    val locationPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val granted = grants[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            grants[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        if (granted) {
            locationGranted = true
            ptpAttach = true
            vm.setPtpGpsEnabled(true)
        } else {
            ptpAttach = false
            vm.setPtpGpsEnabled(false)
            Toast.makeText(context, "没有定位权限，Wi‑Fi GPS 推送无法开启", Toast.LENGTH_SHORT).show()
        }
    }

    val intervalLabel = if (interval >= 60) "1 小时" else "$interval 分钟"
    val choices = listOf(
        GpsChoice(
            "推送间隔",
            "移动超过 30 米时自动 60 秒一包；静止时按这里的间隔推送，蓝牙与 Wi‑Fi PTP 共用",
            intervalLabel,
            listOf("1 分钟", "2 分钟", "3 分钟", "5 分钟", "10 分钟", "30 分钟", "1 小时")
        ) { v ->
            interval = if (v == "1 小时") 60 else v.substringBefore(" 分钟").toIntOrNull() ?: 5
            ble.setPushInterval(interval)
            vm.setPtpGpsIntervalMinutes(interval)
        },
        GpsChoice(
            "定位精度",
            "高精度只用 GPS；均衡 GPS + 网络；低功耗只用网络",
            accuracyName(accuracy),
            listOf("高精度", "均衡", "低功耗")
        ) { v ->
            accuracy = when (v) {
                "高精度" -> "high"
                "低功耗" -> "low"
                else -> "balanced"
            }
            ble.setLocationAccuracy(accuracy)
        }
    )

    val current = pick
    if (current != null) {
        SettingsSubPage(title = current.title, onBack = { pick = null }) {
            SettingCard {
                current.options.forEachIndexed { index, item ->
                    if (index > 0) SettingDivider()
                    val active = item == current.current
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                current.onPick(item)
                                pick = null
                            }
                            .padding(horizontal = 16.dp, vertical = 15.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            item,
                            fontSize = 14.sp,
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (active) DoukColors.accent else DoukColors.textPrimary,
                            modifier = Modifier.weight(1f)
                        )
                        if (active) {
                            Icon(
                                Icons.Rounded.Check,
                                contentDescription = null,
                                tint = DoukColors.accent,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                current.subtitle,
                fontSize = 12.sp,
                color = DoukColors.textTertiary,
                lineHeight = 18.sp,
                modifier = Modifier.padding(horizontal = 4.dp)
            )
            Spacer(modifier = Modifier.height(168.dp))
        }
        return
    }

    // 总开关与「蓝牙 GPS 附加」开关已按反馈移除：进到这个页面就是启用状态，
    // 蓝牙推送跟着蓝牙链路自动走；Wi‑Fi PTP 开关保留为用户显式选择。
    LaunchedEffect(Unit) {
        DoukPrefs.gpsEnabled = true
        DoukPrefs.gpsAttachBle = true
        bleAttach = true
        ble.setGpsEnabled(true)
        ble.setPushInterval(interval)
        vm.setPtpGpsIntervalMinutes(interval)
        if (ptpAttach && !locationGranted) {
            ptpAttach = false
            vm.setPtpGpsEnabled(false)
        }
    }

    SettingsSubPage(title = "GPS 定位", onBack = onBack) {
        SettingCard {
            SettingSwitchRow(
                "导入图片时附加",
                "把相机照片导入应用时补上手机坐标；照片本身已有定位就不覆盖",
                importAttach
            ) { importAttach = it; DoukPrefs.gpsAttachImport = it }
            SettingDivider()
            SettingSwitchRow(
                "导入时选择地点",
                "导入前弹出地点确认，可改用手机当前定位或手动填写坐标",
                choosePlace,
                enabled = importAttach
            ) { choosePlace = it; DoukPrefs.gpsChoosePlaceOnImport = it }
        }

        Spacer(modifier = Modifier.height(18.dp))
        SectionTitle("推送设置")
        SettingCard {
            choices.forEachIndexed { index, choice ->
                if (index > 0) SettingDivider()
                SettingRow(choice.title, choice.subtitle, choice.current) { pick = choice }
            }
        }

        Spacer(modifier = Modifier.height(18.dp))
        SectionTitle("Wi‑Fi PTP 推送")
        SettingCard {
            SettingSwitchRow(
                "连接 Wi‑Fi 时推送位置",
                "连接相机 Wi‑Fi（连接至智能设备 / STA）后，通过 PTP 0x9523 把手机定位写进机身；不再每包先清空，也不依赖蓝牙",
                ptpAttach
            ) { checked ->
                if (checked && !locationGranted) {
                    locationPermission.launch(
                        arrayOf(
                            Manifest.permission.ACCESS_FINE_LOCATION,
                            Manifest.permission.ACCESS_COARSE_LOCATION
                        )
                    )
                } else {
                    ptpAttach = checked
                    vm.setPtpGpsEnabled(checked)
                }
            }
            SettingDivider()
            SettingSwitchRow(
                "同时校准相机时间",
                "连接后校一次，之后每 30 分钟校一次；关掉只写 GPS，不再每包发 0x952A",
                ptpSyncTime,
                enabled = ptpAttach
            ) {
                ptpSyncTime = it
                vm.setPtpGpsSyncTime(it)
            }
            if (ptpAttach) {
                SettingDivider()
                SettingRow(
                    "立即推送一次",
                    if (ptpSyncTime) "手动触发一轮 GPS 写入；距离上次校时满 30 分钟才会先校时"
                    else "手动触发一轮 GPS 写入（校时已关闭）；自动推送暂停后也可用它恢复",
                    if (vm.isConnected) "立即" else "需连接",
                    enabled = vm.isConnected
                ) { vm.pushPtpGpsNow() }
            }
            // 推送结果统一放在「立即推送一次」下面：用户先操作，再往下看时间/精度/海拔，
            // 不用在开关和按钮之间来回找。
            SettingDivider()
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                SettingInfoRow("推送时间", ptpLastPushText)
                SettingInfoRow("定位精度", ptpAccuracyText)
                SettingInfoRow("海拔", ptpAltitudeText)
                SettingInfoRow("相机时间", ptpClockText)
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    ptpStatus.detail,
                    fontSize = 12.sp,
                    color = if (ptpStatus.phase ==
                        com.lutcamera.lutcamerapro.network.nikon.gps.NikonPtpGpsScheduler.Phase.PAUSED
                    ) DoukColors.accent else DoukColors.textSecondary,
                    lineHeight = 18.sp
                )
                if (ptpStatus.lastError != null &&
                    ptpStatus.phase != com.lutcamera.lutcamerapro.network.nikon.gps.NikonPtpGpsScheduler.Phase.SENT
                ) {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        ptpStatus.lastError,
                        fontSize = 11.sp,
                        color = DoukColors.textTertiary,
                        lineHeight = 16.sp
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(18.dp))
        SectionTitle("蓝牙推送")
        SettingCard {
            SettingSwitchRow(
                "同时校准相机时间",
                "每次推送位置时把手机时间写入相机，避免 EXIF 时间偏差",
                syncTime,
                enabled = masterOn
            ) {
                syncTime = it
                ble.setSyncTime(it)
            }
            SettingDivider()
            SettingRow(
                "立即推送一次",
                "把手机当前定位通过蓝牙写入相机",
                if (blePhase == com.lutcamera.lutcamerapro.network.nikon.ble.BleGpsClient.Phase.READY)
                    "立即" else "连接后",
                enabled = blePhase == com.lutcamera.lutcamerapro.network.nikon.ble.BleGpsClient.Phase.READY
            ) {
                val queued = ble.pushLocationNow()
                Toast.makeText(
                    context,
                    if (queued) "已开始推送蓝牙定位" else "蓝牙还没连上，请先在设备页连接相机",
                    Toast.LENGTH_SHORT
                ).show()
            }
            SettingDivider()
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                Text(
                    "海拔补齐：本次定位没有高度时，自动按经纬度查询公开高程服务；不再单独提供开关。",
                    fontSize = 12.sp,
                    color = DoukColors.textTertiary,
                    lineHeight = 17.sp
                )
            }
        }

        Spacer(modifier = Modifier.height(18.dp))
        SectionTitle("最近一次推送")
        SettingCard {
            val lastAt = sp.getLong("last_push_at", 0L)
            val lastPlace = sp.getString("last_push_place", "") ?: ""
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
                Text(
                    if (lastAt > 0) java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA)
                        .format(java.util.Date(lastAt)) else "还没有成功推送",
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    color = DoukColors.textPrimary
                )
                if (lastPlace.isNotBlank()) {
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(lastPlace, fontSize = 12.sp, color = DoukColors.textSecondary)
                }
                Spacer(modifier = Modifier.height(3.dp))
                Text(
                    "以相机回执为准，只有相机确认收到位置才会更新这里",
                    fontSize = 11.sp,
                    color = DoukColors.textTertiary
                )
            }
        }

        Spacer(modifier = Modifier.height(120.dp))
    }
}

private data class DownloadOption(
    val title: String,
    val subtitle: String,
    val value: String,
    val options: List<String>,
    val onPick: (String) -> Unit
)

/**
 * 设置页所有二级页共用的外壳：顶部返回 + 标题，内容整屏滚动。
 * 设置项点开都进这里，不再用弹窗压住原页面。
 */
@Composable
private fun SettingsSubPage(
    title: String,
    onBack: () -> Unit,
    scrollable: Boolean = true,
    content: @Composable ColumnScope.() -> Unit
) {
    BackHandler(onBack = onBack)
    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 6.dp, end = DoukSpace.page, top = DoukSpace.sm, bottom = DoukSpace.xxs),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack, modifier = Modifier.size(44.dp)) {
                Icon(
                    Icons.Rounded.ArrowBack,
                    contentDescription = "返回",
                    tint = DoukColors.textPrimary,
                    modifier = Modifier.size(20.dp)
                )
            }
            Text(title, style = DoukType.h1, color = DoukColors.textPrimary)
        }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .then(
                    if (scrollable) Modifier.verticalScroll(rememberScrollState())
                    else Modifier
                )
                .padding(horizontal = DoukSpace.page)
        ) {
            Spacer(modifier = Modifier.height(DoukSpace.sm))
            content()
            // 底部留白：设置页外面压着底部 tab 栏，不留白最后几行会被挡住
            Spacer(modifier = Modifier.height(124.dp))
        }
    }
}

/** 参数排序页的「拍摄 / 视频」切换胶囊。 */
@Composable
private fun SortModePill(text: String, active: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(percent = 50))
            .background(if (active) DoukColors.accent else DoukColors.surfaceMuted)
            .clickable(onClick = onClick)
            .padding(horizontal = 22.dp, vertical = 9.dp)
    ) {
        Text(
            text,
            fontSize = 13.sp,
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
            color = if (active) Color.White else DoukColors.textSecondary
        )
    }
}

/** 子页里的一级动作按钮：整行、胶囊圆角、主题色。 */
@Composable
private fun SheetPrimaryButton(text: String, enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(percent = 50))
            .background(if (enabled) DoukColors.accent else DoukColors.accent.copy(alpha = 0.22f))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(vertical = 14.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
            color = if (enabled) Color.White else Color.White.copy(alpha = 0.55f)
        )
    }
}

/** 子页里的二级动作按钮：描边、与主按钮区分，避免两行实心色块抢焦点。 */
@Composable
private fun SheetSecondaryButton(text: String, enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(percent = 50))
            .background(DoukColors.accent.copy(alpha = if (enabled) 0.08f else 0.03f))
            .border(1.dp, DoukColors.accent.copy(alpha = if (enabled) 0.55f else 0.2f), RoundedCornerShape(percent = 50))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(vertical = 14.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
            color = DoukColors.accent.copy(alpha = if (enabled) 1f else 0.45f)
        )
    }
}

/**
 * 「自动下载」与「下载保护文件」共用的一屏：顶部返回 + 开关 + 图片/视频的
 * 大小、格式、保存位置。两个入口各自 remember 自己的状态，互不影响。
 */
@Composable
private fun DownloadPanel(
    title: String,
    enabledTitle: String,
    enabledSubtitle: String,
    enabled: Boolean,
    onEnabled: (Boolean) -> Unit,
    options: List<DownloadOption>,
    onBack: () -> Unit,
    footnote: String? = null,
    // 顶部总开关关闭时，下面所有回传规则一起置灰、点不动
    optionsEnabled: Boolean = true,
    extraContent: @Composable ColumnScope.() -> Unit = {}
) {
    BackHandler(onBack = onBack)
    var pick by remember { mutableStateOf<DownloadOption?>(null) }

    val current = pick
    if (current != null) {
        // 二级选择同样整屏进入，不再弹窗
        SettingsSubPage(title = current.title, onBack = { pick = null }) {
            SettingCard {
                current.options.forEachIndexed { index, item ->
                    if (index > 0) SettingDivider()
                    val active = item == current.value
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                current.onPick(item)
                                pick = null
                            }
                            .padding(horizontal = 16.dp, vertical = 15.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            item,
                            fontSize = 14.sp,
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (active) DoukColors.accent else DoukColors.textPrimary,
                            modifier = Modifier.weight(1f)
                        )
                        if (active) {
                            Icon(
                                Icons.Rounded.Check,
                                contentDescription = null,
                                tint = DoukColors.accent,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(30.dp))
        }
        return
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 6.dp, end = DoukSpace.page, top = DoukSpace.sm, bottom = DoukSpace.xxs),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack, modifier = Modifier.size(44.dp)) {
                Icon(
                    Icons.Rounded.ArrowBack,
                    contentDescription = "返回",
                    tint = DoukColors.textPrimary,
                    modifier = Modifier.size(20.dp)
                )
            }
            Text(title, style = DoukType.h1, color = DoukColors.textPrimary)
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = DoukSpace.page)
        ) {
            SettingCard {
                SettingSwitchRow(
                    title = enabledTitle,
                    subtitle = enabledSubtitle,
                    checked = enabled,
                    onCheckedChange = onEnabled
                )
            }

            Spacer(modifier = Modifier.height(18.dp))
            SectionTitle("回传规则")
            SettingCard {
                options.forEachIndexed { index, option ->
                    if (index > 0) SettingDivider()
                    SettingRow(option.title, option.subtitle, option.value, enabled = optionsEnabled) {
                        if (optionsEnabled) pick = option
                    }
                }
            }

            Spacer(modifier = Modifier.height(18.dp))
            extraContent()

            Spacer(modifier = Modifier.height(12.dp))
            Text(
                footnote ?: if (enabled) "已开启：符合上面规则的照片与视频会在连接相机后排队回传。" else
                    "当前是关闭状态：不会自动回传，只能在图库里手动保存单张。",
                style = DoukType.caption,
                color = DoukColors.textTertiary,
                modifier = Modifier.padding(horizontal = DoukSpace.xxs)
            )
            Spacer(modifier = Modifier.height(30.dp))
        }
    }
}

/** 「导出预设」独立整屏：逐组勾选或全选，不弹窗 */
@Composable
private fun PresetExportPanel(
    selection: Set<String>,
    onSelectionChange: (Set<String>) -> Unit,
    onBack: () -> Unit,
    onExport: () -> Unit
) {
    BackHandler(onBack = onBack)
    val allSelected = selection.size == DoukPreset.groups.size
    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 6.dp, end = DoukSpace.page, top = DoukSpace.sm, bottom = DoukSpace.xxs),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack, modifier = Modifier.size(44.dp)) {
                Icon(
                    Icons.Rounded.ArrowBack,
                    contentDescription = "返回",
                    tint = DoukColors.textPrimary,
                    modifier = Modifier.size(20.dp)
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Text("导出预设", style = DoukType.h1, color = DoukColors.textPrimary)
                Text(
                    "勾选要带到另一台设备的内容",
                    style = DoukType.caption,
                    color = DoukColors.textSecondary
                )
            }
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = DoukSpace.page)
        ) {
            SettingCard {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            onSelectionChange(
                                if (allSelected) emptySet() else DoukPreset.allSelection()
                            )
                        }
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("全选", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = DoukColors.textPrimary)
                        Text(
                            "设备、下载、通用、外观、图库、图像编辑、LUT 与滤镜",
                            fontSize = 11.sp,
                            color = DoukColors.textSecondary
                        )
                    }
                    Checkbox(
                        checked = allSelected,
                        onCheckedChange = null,
                        colors = CheckboxDefaults.colors(
                            checkedColor = DoukColors.accent,
                            uncheckedColor = DoukColors.textTertiary
                        )
                    )
                }
                DoukPreset.groups.forEach { group ->
                    SettingDivider()
                    val checked = group.key in selection
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                onSelectionChange(
                                    if (checked) selection - group.key else selection + group.key
                                )
                            }
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(group.title, fontSize = 14.sp, color = DoukColors.textPrimary)
                            Text(group.subtitle, fontSize = 11.sp, color = DoukColors.textSecondary)
                        }
                        Checkbox(
                            checked = checked,
                            onCheckedChange = null,
                            colors = CheckboxDefaults.colors(
                                checkedColor = DoukColors.accent,
                                uncheckedColor = DoukColors.textTertiary
                            )
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                "导出为 .zip 预设包，勾选「LUT 与滤镜」时会连 .cube / .xmp 原文件一起打包。导入时只覆盖所选分组，没选的组保持不变。",
                fontSize = 12.sp,
                color = DoukColors.textSecondary,
                lineHeight = 18.sp
            )
            Spacer(modifier = Modifier.height(24.dp))
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = DoukSpace.page, vertical = DoukSpace.sm)
        ) {
            SheetPrimaryButton(
                if (selection.isEmpty()) "请至少选择一组" else "导出 ${selection.size} 组预设"
            ) {
                if (selection.isNotEmpty()) onExport()
            }
        }
    }
}

/** 反馈与建议：两个入口 —— 只保存诊断包，或打开邮件（诊断包可选，默认带上）。 */
@Composable
private fun FeedbackPanel(
    onBack: () -> Unit,
    onSaveDiagnostics: (String) -> Unit,
    onSendMail: (Boolean, String) -> Unit
) {
    BackHandler(onBack = onBack)
    var showSaveDialog by remember { mutableStateOf(false) }
    var showMailDialog by remember { mutableStateOf(false) }
    var attachLogs by remember { mutableStateOf(true) }
    var issue by remember { mutableStateOf("") }
    var saveIssue by remember { mutableStateOf("") }

    SettingsSubPage(title = "反馈与建议", onBack = onBack) {
        Text(
            "遇到闪退、连不上相机、按钮没反应，把诊断包一起发过来最快。诊断包只含设备信息、运行日志、相机协议交互和崩溃堆栈，不含照片、视频和 LUT 原文件。",
            fontSize = 12.sp,
            color = DoukColors.textSecondary,
            lineHeight = 18.sp
        )
        Spacer(modifier = Modifier.height(16.dp))
        SettingCard {
            SettingRow("保存诊断日志", "生成 ZIP 存到手机，之后自己决定怎么发") {
                showSaveDialog = true
            }
            SettingDivider()
            SettingRow(
                "发送邮箱",
                "收件人已填 $FEEDBACK_MAIL；先写问题描述，邮件正文和诊断包都会带上",
            ) { showMailDialog = true }
        }
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            "邮件由你本机的邮件客户端发出，应用不会在后台自动发送任何内容。收件邮箱：$FEEDBACK_MAIL",
            fontSize = 12.sp,
            color = DoukColors.textTertiary,
            lineHeight = 18.sp
        )
        Spacer(modifier = Modifier.height(30.dp))
    }

    if (showSaveDialog) {
        DoukAlertDialog(
            onDismissRequest = { showSaveDialog = false },
            title = { Text("保存诊断日志", color = DoukColors.textPrimary) },
            text = {
                Column {
                    OutlinedTextField(
                        value = saveIssue,
                        onValueChange = { if (it.length <= 600) saveIssue = it },
                        label = { Text("问题描述（可选）") },
                        placeholder = { Text("例如：连上相机后点快门没反应，重启 App 仍然如此") },
                        minLines = 3,
                        maxLines = 6,
                        modifier = Modifier.fillMaxWidth(),
                        shape = DoukShapes.cardSmall,
                        supportingText = { Text("${saveIssue.length}/600 · 会写进诊断包 issue.txt") }
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        "不填也能保存；填了的话，收到日志的人能直接看到现场问题。",
                        fontSize = 12.sp,
                        color = DoukColors.textTertiary,
                        lineHeight = 18.sp
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showSaveDialog = false
                        onSaveDiagnostics(saveIssue.trim())
                    }
                ) { Text("保存", color = DoukColors.accent) }
            },
            dismissButton = {
                TextButton(onClick = { showSaveDialog = false }) {
                    Text("取消", color = DoukColors.textTertiary)
                }
            }
        )
    }

    if (showMailDialog) {
        DoukAlertDialog(
            onDismissRequest = { showMailDialog = false },
            title = { Text("发送反馈邮件", color = DoukColors.textPrimary) },
            text = {
                Column {
                    OutlinedTextField(
                        value = issue,
                        onValueChange = { if (it.length <= 600) issue = it },
                        label = { Text("问题描述") },
                        placeholder = { Text("例如：连上相机后点快门没反应，重启 App 仍然如此") },
                        minLines = 3,
                        maxLines = 6,
                        modifier = Modifier.fillMaxWidth(),
                        shape = DoukShapes.cardSmall,
                        supportingText = { Text("${issue.length}/600 · 会写进邮件正文和诊断包") }
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { attachLogs = !attachLogs },
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(
                            checked = attachLogs,
                            onCheckedChange = { attachLogs = it },
                            colors = CheckboxDefaults.colors(checkedColor = DoukColors.accent)
                        )
                        Text(
                            "附带诊断日志（推荐）",
                            fontSize = 14.sp,
                            color = DoukColors.textPrimary
                        )
                    }
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        "诊断包含设备与系统信息、运行日志、相机协议交互记录、崩溃堆栈；不含照片、视频和 LUT 原文件。",
                        fontSize = 12.sp,
                        color = DoukColors.textTertiary,
                        lineHeight = 18.sp
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = issue.isNotBlank(),
                    onClick = {
                        showMailDialog = false
                        onSendMail(attachLogs, issue.trim())
                    }
                ) { Text("发送邮箱", color = if (issue.isNotBlank()) DoukColors.accent else DoukColors.textTertiary) }
            },
            dismissButton = {
                TextButton(onClick = { showMailDialog = false }) {
                    Text("取消", color = DoukColors.textTertiary)
                }
            }
        )
    }
}

/** 「关于」单独一屏：从设置页点关于入口才进来，里面才是各个分类 */
@Composable
private fun AboutPanel(
    onBack: () -> Unit,
    onCheckUpdate: () -> Unit,
    onChangelog: () -> Unit,
    onFeedback: () -> Unit,
    onTerms: () -> Unit,
    onDonate: () -> Unit,
    language: String,
    onLanguage: () -> Unit
) {
    BackHandler(onBack = onBack)
    // 权限说明已经从「通用」搬到关于里，仍然是一个独立全屏页
    var showPermission by remember { mutableStateOf(false) }
    var showLicenses by remember { mutableStateOf(false) }
    if (showLicenses) {
        SettingsSubPage(title = "开源许可", onBack = { showLicenses = false }) {
            InfoLines(OPEN_SOURCE_LINES)
        }
        return
    }
    if (showPermission) {
        SettingsSubPage(title = "权限说明", onBack = { showPermission = false }) {
            Text(
                "下面按功能列出每一项系统权限的用途。只有你开启对应功能时才会真正调用，全部记录只留在本机。",
                fontSize = 12.sp,
                color = DoukColors.textSecondary,
                lineHeight = 18.sp
            )
            Spacer(modifier = Modifier.height(16.dp))
            SettingCard {
                Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                    PermissionLine("网络（Wi-Fi / 本地网络）", "与相机建立 PTP/IP 连接，走 15740 端口；也用于读取详情页的地图瓦片。")
                    PermissionLine("USB 设备", "以 PTP 方式读取相机机身照片与参数，只在你插线并点允许后生效。")
                    PermissionLine("位置", "拍摄时把手机 GPS 写进照片或推送给相机；蓝牙 GPS 推送同样依赖它。")
                    PermissionLine("附近的设备（蓝牙）", "只用于向相机推送定位，不承担图传与遥控。")
                    PermissionLine("通知", "连上相机或蓝牙推送期间保持前台服务，避免后台被系统冻结。")
                    PermissionLine("照片与文件", "读取相机回传的图片、导入 LUT 与导出日志。")
                    PermissionLine("手机相册", "仅在图库切到「手机」来源时读取缩略图，不上传、不修改。")
                    PermissionLine("麦克风", "仅在监看页开启「音频电平」时采样环境声做参考电平，不录音、不上传。")
                }
            }
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                "除在线高程查询外，以上权限只在对应功能开启时使用，数据不上传到任何服务器。",
                fontSize = 12.sp,
                color = DoukColors.textTertiary
            )
            Spacer(modifier = Modifier.height(30.dp))
        }
        return
    }
    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 6.dp, end = DoukSpace.page, top = DoukSpace.sm, bottom = DoukSpace.xxs),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack, modifier = Modifier.size(44.dp)) {
                Icon(
                    Icons.Rounded.ArrowBack,
                    contentDescription = "返回",
                    tint = DoukColors.textPrimary,
                    modifier = Modifier.size(20.dp)
                )
            }
            Text(
                "关于",
                style = DoukType.h1,
                color = DoukColors.textPrimary
            )
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = DoukSpace.page)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(DoukShapes.card)
                    .doukFlatSurface(DoukShapes.card)
                    .padding(vertical = DoukSpace.xl),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box(
                    modifier = Modifier
                        .size(76.dp)
                        .clip(DoukShapes.card),
                    contentAlignment = Alignment.Center
                ) {
                    Image(
                        painter = painterResource(id = R.drawable.lenslink_app_icon),
                        contentDescription = "连镜",
                        modifier = Modifier.fillMaxSize(),
                        contentScale = ContentScale.Crop
                    )
                }
                Spacer(modifier = Modifier.height(DoukSpace.sm))
                Text("连镜", style = DoukType.h2, color = DoukColors.textPrimary)
                Spacer(modifier = Modifier.height(3.dp))
                Text("版本 $APP_VERSION", style = DoukType.caption, color = DoukColors.textSecondary)
            }

            Spacer(modifier = Modifier.height(18.dp))
            SettingCard {
                SettingRow("支持作者", "扫码赞赏") { onDonate() }
                SettingDivider()
                SettingRow("检查更新", "从 GitHub 检查最新版本") { onCheckUpdate() }
                SettingDivider()
                SettingRow("更新日志", "只看当前版本及以后") { onChangelog() }
                SettingDivider()
                SettingRow("反馈与建议", "保存日志或发邮件给作者") { onFeedback() }
                SettingDivider()
                SettingRow("使用条款", "数据使用与免责说明") { onTerms() }
                SettingDivider()
                SettingRow("权限说明", "各功能需要的系统权限") { showPermission = true }
                SettingDivider()
                SettingRow("开源许可", "第三方组件、许可证与源码地址") { showLicenses = true }
            }
            Spacer(modifier = Modifier.height(30.dp))
        }
    }
}

/** 「设备图片」弹窗里的一个动作行：整行可点，文字带颜色 */
@Composable
private fun PhotoSheetAction(label: String, tint: Color, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = tint)
    }
}

@Composable
private fun InfoDialog(title: String, lines: List<String>, onClose: () -> Unit) {
    DoukAlertDialog(
        onDismissRequest = onClose,
        confirmButton = { TextButton(onClick = onClose) { Text("知道了") } },
        title = { Text(title) },
        text = {
            Column(modifier = Modifier.height(360.dp).verticalScroll(rememberScrollState())) {
                lines.forEach { line ->
                    if (line.isBlank()) {
                        Spacer(modifier = Modifier.height(6.dp))
                    } else {
                        Text(
                            line,
                            fontSize = 13.sp,
                            color = DoukColors.textSecondary,
                            modifier = Modifier.padding(vertical = 3.dp),
                            lineHeight = 19.sp
                        )
                    }
                }
            }
        }
    )
}

@Composable
private fun StorageLine(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, fontSize = 13.sp, color = DoukColors.textPrimary, modifier = Modifier.weight(1f))
        Text(value, fontSize = 13.sp, color = DoukColors.textSecondary)
    }
}

@Composable
private fun PermissionLine(title: String, body: String) {
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
        Text(title, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = DoukColors.textPrimary)
        Spacer(modifier = Modifier.height(3.dp))
        Text(body, fontSize = 12.sp, color = DoukColors.textSecondary, lineHeight = 18.sp)
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text = text,
        style = DoukType.section,
        color = DoukColors.textSecondary,
        modifier = Modifier.padding(bottom = DoukSpace.xs, start = DoukSpace.xxs)
    )
}

@Composable
private fun SettingCard(content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(DoukShapes.cardSmall)
            .doukFlatSurface(DoukShapes.cardSmall)
    ) {
        content()
    }
}

@Composable
private fun SettingRow(
    title: String,
    subtitle: String,
    value: String? = null,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.38f)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = DoukSpace.md, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = DoukType.body, fontWeight = FontWeight.Medium, color = DoukColors.textPrimary)
            if (subtitle.isNotBlank()) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(subtitle, style = DoukType.caption, color = DoukColors.textSecondary)
            }
        }
        if (value != null) {
            Text(value, style = DoukType.caption, color = DoukColors.textTertiary, modifier = Modifier.padding(end = 6.dp))
        }
        Icon(
            Icons.Rounded.ChevronRight,
            contentDescription = null,
            tint = DoukColors.textTertiary,
            modifier = Modifier.size(16.dp)
        )
    }
}

@Composable
private fun SettingInfoRow(title: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            title,
            style = DoukType.caption,
            color = DoukColors.textSecondary,
            modifier = Modifier.weight(1f)
        )
        Text(
            value,
            style = DoukType.caption,
            color = DoukColors.textPrimary,
            textAlign = androidx.compose.ui.text.style.TextAlign.End,
            modifier = Modifier.weight(1.4f)
        )
    }
}

@Composable
private fun SettingSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.38f)
            .padding(horizontal = DoukSpace.md, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = DoukType.body, fontWeight = FontWeight.Medium, color = DoukColors.textPrimary)
            Spacer(modifier = Modifier.height(2.dp))
            Text(subtitle, style = DoukType.caption, color = DoukColors.textSecondary)
        }
        Switch(
            checked = checked,
            onCheckedChange = if (enabled) onCheckedChange else null,
            enabled = enabled,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.White,
                checkedTrackColor = DoukColors.accent,
                uncheckedThumbColor = Color.White,
                uncheckedTrackColor = DoukColors.surfaceMuted
            )
        )
    }
}

@Composable
private fun SettingDivider() {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = DoukSpace.md)
            .height(1.dp)
            .background(DoukColors.divider)
    )
}

/** Context 可能是 ContextThemeWrapper，逐层找到 Activity 才能 recreate。 */
private fun Context.findActivity(): Activity? {
    var ctx: Context? = this
    while (ctx is ContextWrapper) {
        if (ctx is Activity) return ctx
        ctx = ctx.baseContext
    }
    return ctx as? Activity
}




