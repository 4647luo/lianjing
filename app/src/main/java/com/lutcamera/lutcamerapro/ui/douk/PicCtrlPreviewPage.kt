package com.lutcamera.lutcamerapro.ui.douk

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.lutcamera.lutcamerapro.R
import com.lutcamera.lutcamerapro.ui.screens.connect.nikon.NikonViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.math.max
import kotlin.math.min

/**
 * 优化校准预览：顶部导入一张参考图，下面把资源库里所有能写进 C-1~C-9 的滤镜
 * 用同一条曲线/饱和度算法画成缩略图；点缩略图选目标槽位后写入。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun PicCtrlPreviewPage(vm: NikonViewModel, onBack: () -> Unit) {
    val context = LocalContext.current
    var sample by remember { mutableStateOf<Bitmap?>(null) }
    var sampleLabel by remember { mutableStateOf("内置 NEF 样片") }
    var previewItems by remember { mutableStateOf<List<PreviewItem>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var targetSlot by remember { mutableIntStateOf(1) }
    var msg by remember { mutableStateOf("") }
    var pending by remember { mutableStateOf<PreviewItem?>(null) }
    var confirmOverwrite by remember { mutableStateOf(false) }
    // 点缩略图先打开大图，确认效果后再从大图里点「导入相机」
    var openItem by remember { mutableStateOf<PreviewItem?>(null) }
    // true = 大图里正在看未套滤镜的原图（长按触发，松手恢复）
    var showOriginal by remember { mutableStateOf(false) }
    // 参考图可以从应用图库或手机相册两处导入
    var appPicker by remember { mutableStateOf(false) }
    var appPhotos by remember { mutableStateOf<List<File>>(emptyList()) }
    var appPhotosLoading by remember { mutableStateOf(false) }
    // 非 RAW 参考图不拦截，只先提醒色彩会偏；用户确认后才替换预览底图
    var pendingReference by remember { mutableStateOf<SelectedReference?>(null) }
    val referenceScope = rememberCoroutineScope()

    fun useReference(bitmap: Bitmap, label: String) {
        sample = bitmap
        sampleLabel = label
        appPicker = false
    }

    fun offerReference(bitmap: Bitmap, label: String, isRaw: Boolean) {
        if (isRaw) {
            useReference(bitmap, label)
        } else {
            pendingReference = SelectedReference(bitmap, label)
        }
    }

    val slots = vm.picCtrlSlotInfos
    val target = slots.firstOrNull { it.index == targetSlot }

    BackHandler(onBack = onBack)
    LaunchedEffect(Unit) {
        if (vm.isConnected && slots.isEmpty()) vm.loadPicCtrlSlots()
    }
    LaunchedEffect(slots) {
        if (slots.isNotEmpty()) {
            val current = slots.firstOrNull { it.index == targetSlot }
            if (current == null || current.readFailed) {
                targetSlot = slots.firstOrNull { it.empty && !it.readFailed }?.index
                    ?: slots.firstOrNull { !it.readFailed }?.index
                    ?: targetSlot
            }
        }
    }

    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        referenceScope.launch {
            msg = "正在读取参考图…"
            val name = withContext(Dispatchers.IO) { referenceDisplayName(context, uri) } ?: "参考图"
            val decoded = withContext(Dispatchers.IO) { decodeReferenceUri(context, uri, name) }
            msg = ""
            if (decoded == null) {
                msg = "这张图读不出来，换一张 RAW 或 JPG/PNG 试试"
                return@launch
            }
            offerReference(decoded.bitmap, name, decoded.isRaw)
        }
    }

    LaunchedEffect(context) {
        val loaded = withContext(Dispatchers.IO) {
            val library = runCatching { FilterLibrary.load(context) }.getOrNull()
                ?: return@withContext emptyList()
            val files = DoukPrefs.importedResources(context).associateBy { "res:${it.name}" }
            library.entries.mapNotNull { entry ->
                if (!entry.id.startsWith("res:")) return@mapNotNull null
                val file = files[entry.id] ?: return@mapNotNull null
                val ext = file.extension.lowercase()
                val isNikon = ext in setOf("np3", "ncp", "np2")
                val sourceBytes = if (isNikon) {
                    runCatching { file.readBytes() }.getOrNull()
                } else {
                    null
                }
                val flexible = isNikon && sourceBytes != null &&
                    runCatching {
                        PictureControlCodec.isFlexibleColor(sourceBytes)
                    }.getOrDefault(false)
                val pc = if (isNikon) {
                    sourceBytes?.let {
                        PictureControlCodec.fromNikonBytes(
                            it, entry.label, preferFileFallback = false, allowFlexible = true
                        )
                    }
                } else {
                    library.runtime.lut(entry.id)?.let { lut ->
                        PictureControlCodec.fromLut(lut, PictureControlCodec.asciiName(entry.label))
                    }
                } ?: return@mapNotNull null
                PreviewItem(
                    id = entry.id,
                    label = entry.label,
                    pc = pc,
                    // 原始 NP3 字节：写相机时原样发，不重新拼 614 配方、不改名。
                    rawNikonBytes = sourceBytes,
                    // 灵活颜色也允许写入：只保留曲线+基础参数，效果会有损失，
                    // 但用户在“导入相机”前已经看到提示，选择权交给他。
                    canWrite = true,
                    // 预览页只展示能写进 614 配方的曲线；Flexible Color 只能近似。
                    origin = when {
                        flexible -> "Flexible Color"
                        isNikon -> pc.origin
                        else -> "LUT→曲线"
                    }
                )
            }
        }
        previewItems = loaded
        loading = false
    }

    // 内置参考图换成随包压缩的实拍 NEF 模版（已做轻度降噪、锐化与影调），
    // 只在预览时用，不读原始 NEF，省内存也省解码时间。
    val defaultSample = remember {
        runCatching {
            BitmapFactory.decodeResource(context.resources, R.drawable.lianjing_ref_template)
        }.getOrNull() ?: buildSampleBitmap(640, 420)
    }
    val baseSample = sample ?: defaultSample
    val previewSource = remember(baseSample) { scaleToMax(baseSample, 360) }

    fun importNow(item: PreviewItem) {
        msg = "正在把「${item.label}」写入 C-$targetSlot…"
        // 有原始 NP3 字节就原样发；源文件不改名、不重建。
        vm.importPictureControl(targetSlot, item.pc, item.rawNikonBytes) { r -> msg = r }
    }

    var pendingFlexible by remember { mutableStateOf<PreviewItem?>(null) }

    fun proceedImport(item: PreviewItem): Boolean {
        if (!vm.isConnected) {
            msg = "未连接相机，先连接再写入"
            return false
        }
        if (target == null) {
            msg = "槽位状态未读取，先返回读取一次"
            return false
        }
        if (target.readFailed) {
            msg = "C-$targetSlot 读取失败，禁止写入"
            return false
        }
        if (!target.empty) {
            pending = item
            confirmOverwrite = true
            return false
        }
        importNow(item)
        return true
    }

    // 大图里点「导入相机」走这一条：先做完所有前置检查，需要覆盖时再确认
    fun requestImport(item: PreviewItem): Boolean {
        // Flexible Color 的 614 配方写不进色彩混合器，先明确提示，再让用户决定继续还是取消。
        val flexible = item.rawNikonBytes?.let { PictureControlCodec.isFlexibleColor(it) } == true
        if (flexible) {
            pendingFlexible = item
            return false
        }
        return proceedImport(item)
    }

    LaunchedEffect(appPicker) {
        if (!appPicker) return@LaunchedEffect
        appPhotosLoading = true
        appPhotos = withContext(Dispatchers.IO) {
            GalleryFileOps.appRoots().filter { it.exists() }.flatMap { root ->
                root.walkTopDown().maxDepth(3)
                    .filter { it.isFile && it.extension.lowercase() in REFERENCE_PICK_EXT }
                    .toList()
            }.sortedByDescending { it.lastModified() }.take(40)
        }
        appPhotosLoading = false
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
            Column(modifier = Modifier.weight(1f)) {
                Text("预览校准文件", style = DoukType.h1, color = DoukColors.textPrimary)
                Text(
                    "先看效果，再点图写入 C-1 ~ C-9",
                    fontSize = 11.sp,
                    color = DoukColors.textTertiary
                )
            }
        }

        LazyVerticalGrid(
            columns = GridCells.Fixed(2),
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = DoukSpace.page, end = DoukSpace.page, bottom = 96.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                Column {
                    // 不再占用一整块 220dp 显示原图：参考图的实际效果直接由下面的滤镜卡展示，
                    // 这里只留来源说明和两个导入入口，把纵向空间让给滤镜。
                    PcCard {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "参考图",
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                                color = DoukColors.textPrimary,
                                modifier = Modifier.weight(1f)
                            )
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(percent = 50))
                                    .background(DoukColors.surfaceMuted)
                                    .clickable { appPicker = true }
                                    .padding(horizontal = 11.dp, vertical = 7.dp)
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(
                                        Icons.Rounded.PhotoLibrary,
                                        contentDescription = null,
                                        tint = DoukColors.textSecondary,
                                        modifier = Modifier.size(14.dp)
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text("应用导入", fontSize = 12.sp, color = DoukColors.textSecondary)
                                }
                            }
                            Spacer(Modifier.width(6.dp))
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(percent = 50))
                                    .background(DoukColors.accent)
                                    .clickable { imagePicker.launch(arrayOf("*/*")) }
                                    .padding(horizontal = 11.dp, vertical = 7.dp)
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(
                                        Icons.Rounded.Add,
                                        contentDescription = null,
                                        tint = Color.White,
                                        modifier = Modifier.size(14.dp)
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text("手机导入", fontSize = 12.sp, color = Color.White)
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(14.dp))
                    Text("写入目标槽位", style = DoukType.section, color = DoukColors.textSecondary)
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        (1..9).forEach { index ->
                            PcPill(
                                text = "C-$index",
                                active = targetSlot == index
                            ) { targetSlot = index }
                        }
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        when {
                            !vm.isConnected -> "未连接相机：可以预览，连上后才能写入"
                            target == null -> "槽位状态未读取，先返回点一次「读取」"
                            target.readFailed -> "C-$targetSlot 读取失败，禁止写入；先重读槽位"
                            target.empty -> "C-$targetSlot · 空槽"
                            else -> "C-$targetSlot · 已有「${target.name.ifBlank { "未命名" }}」，导入前会确认覆盖"
                        },
                        fontSize = 11.sp,
                        color = if (target?.readFailed == true) DoukColors.danger else DoukColors.textTertiary
                    )

                    if (msg.isNotBlank()) {
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(msg, fontSize = 12.sp, lineHeight = 18.sp, color = DoukColors.accent)
                    }
                    Spacer(modifier = Modifier.height(14.dp))
                    Text(
                        if (loading) "正在解析资源库…" else "共 ${previewItems.size} 个可写入滤镜；点图即写入",
                        style = DoukType.section,
                        color = DoukColors.textSecondary
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                }
            }

            items(previewItems, key = { it.id }) { item ->
                val preview by produceState<Bitmap?>(null, previewSource, item.id) {
                    value = withContext(Dispatchers.Default) {
                        renderTone(previewSource, item.pc)
                    }
                }
                Column(
                    modifier = Modifier
                        .clip(DoukShapes.cardSmall)
                        .doukFlatSurface(DoukShapes.cardSmall)
                        .combinedClickable(
                            onClick = {
                                showOriginal = false
                                openItem = item
                            },
                            onLongClick = {
                                // 长按直接看这张底图没套滤镜的样子，便于前后对比。
                                showOriginal = true
                                openItem = item
                            }
                        )
                        .padding(6.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            // 不再固定 126dp：按参考图的宽高比撑开，横图矮、竖图高，
                            // 图片不会被 Crop 成一条，卡片的形状和底图一致。
                            .aspectRatio(
                                previewSource.width.toFloat() / previewSource.height.toFloat()
                            )
                            .clip(DoukShapes.cardSmall)
                            .background(DoukColors.surfaceMuted),
                        contentAlignment = Alignment.Center
                    ) {
                        if (preview != null) {
                            Image(
                                bitmap = preview!!.asImageBitmap(),
                                contentDescription = item.label,
                                modifier = Modifier.fillMaxSize(),
                                contentScale = ContentScale.Crop
                            )
                        } else {
                            Text("渲染中…", fontSize = 11.sp, color = DoukColors.textTertiary)
                        }
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        item.label,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = DoukColors.textPrimary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        item.origin,
                        fontSize = 10.sp,
                        color = DoukColors.textTertiary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            if (!loading && previewItems.isEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Text(
                        "资源库里还没有可写入的滤镜。先到「资源」导入 .NP3 / .NCP / .NP2 或 .cube。",
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
                        color = DoukColors.textTertiary,
                        modifier = Modifier.padding(vertical = 18.dp)
                    )
                }
            }
        }
    }

    val viewerSource = remember(baseSample) { scaleToMax(baseSample, 900) }

    // 大图：先看这个滤镜套在参考图上的完整效果，再从底部按钮写入相机
    val viewing = openItem
    if (viewing != null) {
        val bigPreview by produceState<Bitmap?>(null, viewerSource, viewing.id) {
            value = withContext(Dispatchers.Default) {
                renderTone(viewerSource, viewing.pc)
            }
        }
        Dialog(
            onDismissRequest = { openItem = null; showOriginal = false },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.94f))
            ) {
                bigPreview?.let {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 12.dp, vertical = 76.dp)
                            // 长按期间显示未套滤镜的原图，松手恢复滤镜效果。
                            // 不用 detectTapGestures：它只在长按回调里报一次，拿不到“松手”这一刻。
                            .pointerInput(viewing.id) {
                                awaitEachGesture {
                                    awaitFirstDown(requireUnconsumed = false)
                                    val upBeforeLongPress = withTimeoutOrNull(
                                        viewConfiguration.longPressTimeoutMillis
                                    ) { waitForUpOrCancellation() }
                                    if (upBeforeLongPress == null) {
                                        showOriginal = true
                                        waitForUpOrCancellation()
                                        showOriginal = false
                                    }
                                }
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Image(
                            bitmap = if (showOriginal) {
                                viewerSource.asImageBitmap()
                            } else {
                                it.asImageBitmap()
                            },
                            contentDescription = if (showOriginal) "原图" else viewing.label,
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Fit
                        )
                        if (showOriginal) {
                            Text(
                                "原图 · 未套滤镜",
                                fontSize = 11.sp,
                                color = Color.White,
                                modifier = Modifier
                                    .align(Alignment.TopCenter)
                                    .padding(top = 10.dp)
                                    .clip(RoundedCornerShape(percent = 50))
                                    .background(Color.Black.copy(alpha = 0.55f))
                                    .padding(horizontal = 10.dp, vertical = 4.dp)
                            )
                        }
                    }
                }
                IconButton(
                    onClick = { openItem = null; showOriginal = false },
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(18.dp)
                        .size(44.dp)
                ) {
                    Icon(
                        Icons.Rounded.Close,
                        contentDescription = "关闭",
                        tint = Color.White,
                        modifier = Modifier.size(24.dp)
                    )
                }
                Column(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = 26.dp, end = 24.dp),
                    horizontalAlignment = Alignment.End
                ) {
                    Text(viewing.label, fontSize = 14.sp, color = Color.White, fontWeight = FontWeight.SemiBold)
                    Text(viewing.origin, fontSize = 11.sp, color = Color.White.copy(alpha = 0.62f))
                    if (viewing.origin.startsWith("Flexible")) {
                        Text(
                            "应用内写入只有曲线近似；完整效果请用内存卡导入机身",
                            fontSize = 10.sp,
                            color = Color(0xFFFFC46B),
                            modifier = Modifier.padding(top = 3.dp)
                        )
                    }
                }
                Column(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .padding(horizontal = 28.dp, vertical = 22.dp)
                ) {
                    if (msg.isNotBlank()) {
                        Text(
                            msg,
                            fontSize = 11.sp,
                            lineHeight = 16.sp,
                            color = Color.White.copy(alpha = 0.72f),
                            modifier = Modifier.padding(bottom = 8.dp)
                        )
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(percent = 50))
                            .background(Color.White.copy(alpha = 0.10f))
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "写入目标 C-$targetSlot",
                            fontSize = 12.sp,
                            color = Color.White.copy(alpha = 0.78f),
                            modifier = Modifier.weight(1f)
                        )
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(percent = 50))
                                .background(DoukColors.accent)
                                .clickable {
                                    val started = requestImport(viewing)
                                    if (started || pending != null) openItem = null
                                }
                                .padding(horizontal = 16.dp, vertical = 9.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    Icons.Rounded.CameraAlt,
                                    contentDescription = null,
                                    tint = Color.White,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(Modifier.width(5.dp))
                                Text("导入相机", fontSize = 13.sp, color = Color.White)
                            }
                        }
                    }
                }
            }
        }
    }

    // 应用导入：从应用图库里挑一张已落盘的照片做参考图
    if (appPicker) {
        Dialog(
            onDismissRequest = { appPicker = false },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth(0.86f)
                    .clip(RoundedCornerShape(26.dp))
                    .doukCardSurface(RoundedCornerShape(26.dp))
                    .padding(16.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "从应用图库选参考图",
                        style = DoukType.h2,
                        color = DoukColors.textPrimary,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = { appPicker = false }) {
                        Icon(Icons.Rounded.Close, contentDescription = "关闭", tint = DoukColors.textSecondary)
                    }
                }
                if (appPhotosLoading) {
                    Text("正在读取…", fontSize = 12.sp, color = DoukColors.textTertiary)
                } else if (appPhotos.isEmpty()) {
                    Text(
                        "应用图库里还没有照片。先在相机图库下载几张，或用「手机导入」直接选。",
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
                        color = DoukColors.textTertiary
                    )
                } else {
                    LazyVerticalGrid(
                        columns = GridCells.Fixed(3),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(420.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(appPhotos, key = { it.absolutePath }) { file ->
                            val thumb by produceState<Bitmap?>(null, file.absolutePath) {
                                value = withContext(Dispatchers.IO) { decodeThumbFile(file) }
                            }
                            Column(
                                modifier = Modifier
                                    .clip(DoukShapes.cardSmall)
                                    .clickable {
                                        referenceScope.launch {
                                            msg = "正在读取参考图…"
                                            val decoded = withContext(Dispatchers.IO) { decodeReferenceFile(file) }
                                            msg = ""
                                            if (decoded == null) {
                                                msg = "这张图读不出来，换一张 RAW 或 JPG/PNG 试试"
                                            } else {
                                                offerReference(decoded.bitmap, file.name, decoded.isRaw)
                                            }
                                        }
                                    }
                                    .padding(4.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .aspectRatio(1.2f)
                                        .clip(DoukShapes.cardSmall)
                                        .background(DoukColors.surfaceMuted)
                                ) {
                                    if (thumb != null) {
                                        Image(
                                            bitmap = thumb!!.asImageBitmap(),
                                            contentDescription = file.name,
                                            modifier = Modifier.fillMaxSize(),
                                            contentScale = ContentScale.Crop
                                        )
                                    }
                                }
                                Text(
                                    file.name,
                                    fontSize = 10.sp,
                                    color = DoukColors.textTertiary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(top = 4.dp, start = 2.dp, end = 2.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    pendingFlexible?.let { item ->
        DoukAlertDialog(
            onDismissRequest = { pendingFlexible = null },
            title = { Text("这是尼康灵活颜色文件") },
            text = {
                Text(
                    "该文件可能是基于尼康灵活颜色的文件，通过应用导入的色彩可能存在问题，" +
                        "请使用内存卡导入支持的相机。仍要写入 C-$targetSlot 吗？"
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val targetItem = item
                    pendingFlexible = null
                    proceedImport(targetItem)
                }) { Text("继续导入", color = DoukColors.accent) }
            },
            dismissButton = {
                TextButton(onClick = { pendingFlexible = null }) {
                    Text("取消", color = DoukColors.textSecondary)
                }
            }
        )
    }

    if (confirmOverwrite && pending != null) {
        DoukAlertDialog(
            onDismissRequest = { confirmOverwrite = false },
            title = { Text("覆盖 C-$targetSlot？") },
            text = {
                Text(
                    "C-$targetSlot 已有「${target?.name?.ifBlank { "未命名" } ?: "内容"}」，写入「${pending!!.label}」会覆盖它。写前会自动备份，失败会尝试回滚。"
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val item = pending
                    confirmOverwrite = false
                    pending = null
                    if (item != null) importNow(item)
                }) { Text("覆盖并写入", color = DoukColors.danger) }
            },
            dismissButton = {
                TextButton(onClick = { confirmOverwrite = false; pending = null }) {
                    Text("取消", color = DoukColors.textSecondary)
                }
            }
        )
    }

    pendingReference?.let { picked ->
        DoukAlertDialog(
            onDismissRequest = { pendingReference = null },
            title = { Text("参考图不是 RAW") },
            text = {
                Column {
                    Text(
                        "「${picked.label}」不是 RAW 文件。优化校准是按 RAW 的色彩与反差设计的，" +
                            "用 JPG、PNG、HEIC 等图片预览时，颜色有可能不准。"
                    )
                    Spacer(Modifier.height(8.dp))
                    Text("仍要用这张图预览吗？", color = DoukColors.textSecondary)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    useReference(picked.bitmap, picked.label)
                    pendingReference = null
                }) { Text("仍然使用", color = DoukColors.accent) }
            },
            dismissButton = {
                TextButton(onClick = { pendingReference = null }) {
                    Text("换一张", color = DoukColors.textSecondary)
                }
            }
        )
    }
}

private data class PreviewItem(
    val id: String,
    val label: String,
    val pc: PictureControl,
    val rawNikonBytes: ByteArray?,
    val canWrite: Boolean,
    val origin: String
)

private data class SelectedReference(
    val bitmap: Bitmap,
    val label: String
)

private data class DecodedReference(
    val bitmap: Bitmap,
    val isRaw: Boolean
)

private val REFERENCE_RAW_EXT = setOf(
    "nef", "dng", "cr2", "cr3", "arw", "raf", "orf", "rw2", "pef", "srw", "nrw"
)

private val REFERENCE_PICK_EXT = REFERENCE_RAW_EXT + setOf(
    "jpg", "jpeg", "png", "webp", "heic", "heif"
)

private fun isRawReferenceName(name: String): Boolean =
    name.substringAfterLast('.', "").lowercase() in REFERENCE_RAW_EXT

private fun referenceDisplayName(context: Context, uri: Uri): String? {
    val fromProvider = runCatching {
        context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null
        )?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()
    return fromProvider?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment
}

private fun decodeReferenceUri(context: Context, uri: Uri, name: String): DecodedReference? {
    // 文件管理器可能只回一个数字 document id，DISPLAY_NAME 拿不到时未必带扩展名。
    // 所以 RAW 判定不能只看文件名，再补一层 TIFF 文件头嗅探。
    val ext = name.substringAfterLast('.', "").lowercase()
        .takeIf { it in REFERENCE_PICK_EXT } ?: "img"
    val temp = File(context.cacheDir, "picctrl-ref-${System.currentTimeMillis()}.$ext")
    val copied = runCatching {
        context.contentResolver.openInputStream(uri)?.use { input ->
            temp.outputStream().use { output -> input.copyTo(output) }
        } != null
    }.getOrDefault(false)
    if (!copied) {
        temp.delete()
        return null
    }
    return try {
        val raw = isRawReferenceName(name) || looksLikeRawHeader(temp)
        val bmp = if (raw) {
            decodeRawReference(temp) ?: decodeStandardPreviewFile(temp)
        } else {
            decodeStandardPreviewFile(temp)
        }
        bmp?.let { DecodedReference(scaleToMax(it, 900), raw) }
    } finally {
        temp.delete()
    }
}

private fun decodeReferenceFile(file: File): DecodedReference? {
    val raw = ImageDecode.isRawFile(file.name) || looksLikeRawHeader(file)
    val bmp = if (raw) {
        decodeRawReference(file) ?: decodeStandardPreviewFile(file)
    } else {
        decodeStandardPreviewFile(file)
    } ?: return null
    return DecodedReference(scaleToMax(bmp, 900), raw)
}

private fun decodeRawReference(file: File): Bitmap? =
    // 预览校准的参考图也走真 RAW：LibRaw 线性去马赛克 → sRGB，再套完整配方。
    // 内嵌 JPEG 已经带机内曲线，先拿它再叠 NP3 会双重上色，正是之前 RAW 颜色“很奇怪”的来源。
    RawDecode.decode(file, 1600, preview = true)
        ?: ImageDecode.extractEmbeddedPreview(file, 1600)?.asAndroidBitmap()

/** 常见 RAW（NEF/DNG/CR2/ARW/ORF/RW2）都是 TIFF 容器，用文件头兜住没有扩展名的内容 URI。 */
private fun looksLikeRawHeader(file: File): Boolean = runCatching {
    file.inputStream().use { input ->
        val head = ByteArray(4)
        if (input.read(head) < 4) return@use false
        val littleTiff = head[0] == 'I'.code.toByte() &&
            head[1] == 'I'.code.toByte() && head[2] == 42.toByte() && head[3] == 0.toByte()
        val bigTiff = head[0] == 'M'.code.toByte() &&
            head[1] == 'M'.code.toByte() && head[2] == 0.toByte() && head[3] == 42.toByte()
        littleTiff || bigTiff
    }
}.getOrDefault(false)

private fun decodeStandardPreviewFile(file: File): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    val sample = max(1, max(bounds.outWidth, bounds.outHeight) / 1200)
    val opts = BitmapFactory.Options().apply {
        inSampleSize = sample
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }
    val bmp = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return null
    return GalleryFileOps.applyExifOrientation(bmp, GalleryFileOps.exifOrientationOf(file))
}

private fun decodeThumbFile(file: File, maxSide: Int = 220): Bitmap? {
    if (ImageDecode.isRawFile(file.name)) {
        return ImageDecode.decodeThumb(file, maxSide)?.asAndroidBitmap()
    }
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    val sample = max(1, max(bounds.outWidth, bounds.outHeight) / maxSide)
    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
    return BitmapFactory.decodeFile(file.absolutePath, opts)
}

private fun scaleToMax(src: Bitmap, maxSide: Int): Bitmap {
    val longest = max(src.width, src.height)
    if (longest <= maxSide) return src
    val scale = maxSide.toFloat() / longest
    val w = max(1, (src.width * scale).toInt())
    val h = max(1, (src.height * scale).toInt())
    return Bitmap.createScaledBitmap(src, w, h, true)
}
