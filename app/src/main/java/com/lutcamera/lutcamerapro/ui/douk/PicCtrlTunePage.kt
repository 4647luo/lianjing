package com.lutcamera.lutcamerapro.ui.douk

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color as GColor
import android.graphics.ColorSpace
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.net.Uri
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas as ComposeCanvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lutcamera.lutcamerapro.R
import com.lutcamera.lutcamerapro.ui.screens.connect.nikon.NikonViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/** 滤镜中文名 → 机身能显示的 ASCII 名。 */
private val TUNE_FILTER_ASCII = mapOf(
    "鲜明" to "LENS_VIVID", "柔和" to "LENS_SOFT", "胶片" to "LENS_FILM",
    "复古" to "LENS_RETRO", "冷调" to "LENS_COOL", "暖阳" to "LENS_WARM",
    "青橙" to "LENS_TEAL_ORNG", "森系" to "LENS_FOREST", "日落" to "LENS_SUNSET",
    "夜景" to "LENS_NIGHT", "通透" to "LENS_CLEAR", "低饱和" to "LENS_LOWSAT",
    "奶油" to "LENS_CREAM", "港风" to "LENS_HK", "赛博" to "LENS_CYBER"
)

/**
 * 「导入槽位」独立页：选一个底子（机身内置 / 导入的文件 / App 滤镜 / 照片），
 * 用滑块微调影调与参数，右侧实时看到调整前后效果，满意了再写进 C-n。
 */
@Composable
internal fun PicCtrlTunePage(
    vm: NikonViewModel,
    slotIndex: Int,
    onBack: () -> Unit,
    onWritten: (String) -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var base by remember { mutableStateOf<PictureControl?>(null) }
    var baseLabel by remember { mutableStateOf("") }
    var baseName by remember { mutableStateOf("") }
    var baseNikonBytes by remember { mutableStateOf<ByteArray?>(null) }
    var contrast by remember { mutableFloatStateOf(0f) }
    var brightness by remember { mutableFloatStateOf(0f) }
    var saturation by remember { mutableFloatStateOf(0f) }
    var sharp by remember { mutableFloatStateOf(0f) }
    var clarity by remember { mutableFloatStateOf(0f) }
    var strength by remember { mutableFloatStateOf(0.60f) }
    var files by remember { mutableStateOf<List<String>>(emptyList()) }
    var sourcePhoto by remember { mutableStateOf<Bitmap?>(null) }
    var sample by remember { mutableStateOf<Bitmap?>(null) }
    var previewSrc by remember { mutableStateOf<Bitmap?>(null) }
    var previewOut by remember { mutableStateOf<Bitmap?>(null) }
    var msg by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var building by remember { mutableStateOf(false) }
    var confirmWrite by remember { mutableStateOf(false) }

    // 换底子时把微调归零，先让人看到这个底子本来的样子
    fun pickBase(pc: PictureControl?, label: String, rawNikon: ByteArray? = null) {
        base = pc
        baseLabel = label
        baseName = pc?.name.orEmpty()
        baseNikonBytes = rawNikon
        contrast = 0f
        brightness = 0f
        saturation = 0f
        sharp = 0f
        clarity = 0f
    }

    LaunchedEffect(Unit) {
        sample = withContext(Dispatchers.IO) {
            runCatching {
                BitmapFactory.decodeResource(context.resources, R.drawable.lianjing_ref_template)
            }.getOrNull() ?: buildSampleBitmap()
        }
        if (previewSrc == null) previewSrc = sample
        files = withContext(Dispatchers.IO) {
            DoukPrefs.importedResources(context).map { it.name }
        }
        if (vm.isConnected && vm.builtinPcInfos.isEmpty()) vm.loadBuiltinPcs()
    }

    val hasEdits = contrast != 0f || brightness != 0f || saturation != 0f ||
        sharp != 0f || clarity != 0f
    val tuned = remember(base, baseName, contrast, brightness, saturation, sharp, clarity) {
        base?.let { b ->
            val curve = tuneCurve(b.curve, contrast, brightness)
            b.copy(
                // 不再强改成 TUNE_Cx：沿用导入文件自己的名字。
                name = PictureControlCodec.asciiName(baseName.ifBlank { b.name }),
                curve = curve,
                params = b.params.copy(
                    sharp = sharp,
                    clarity = clarity,
                    saturation = saturation
                )
            )
        }
    }

    LaunchedEffect(previewSrc, tuned) {
        val src = previewSrc
        val out = tuned
        if (src == null || out == null) {
            previewOut = null
            return@LaunchedEffect
        }
        previewOut = withContext(Dispatchers.Default) { renderTone(src, out) }
    }

    val photoPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val bmp = withContext(Dispatchers.IO) { decodeTunePhoto(context, uri) } ?: return@launch
            sourcePhoto = bmp
            previewSrc = bmp
            building = true
            msg = "正在分析照片…"
            val pc = withContext(Dispatchers.Default) {
                PictureControlCodec.fromPhoto(bmp, "LENS_PHOTO", strength)
            }
            pickBase(pc, "参考照片")
            building = false
            msg = "已按照片取到基础影调：" + PictureControlCodec.describe(pc)
        }
    }

    // 导入槽位里直接选手机文件：先复制进资源库，再当成底子微调，不再走「导入预设」直写。
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val name = displayNameOf(context, uri) ?: "preset.np3"
        val e = ext(name)
        if (e !in setOf("np3", "ncp", "np2", "cube", "3dl", "look")) {
            msg = "只支持 .NP3 / .NCP / .NP2 / .cube / .3dl / .look"
            return@rememberLauncherForActivityResult
        }
        building = true
        msg = "正在导入 $name…"
        scope.launch {
            val isNikon = e in setOf("np3", "ncp", "np2")
            val maxBytes = if (isNikon) PictureControlCodec.MAX_NIKON_FILE_BYTES.toLong() else 32L * 1024 * 1024
            val fileOk = withContext(Dispatchers.IO) {
                runCatching {
                    val f = java.io.File(DoukPrefs.lutDir(context), name)
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        f.outputStream().use { out ->
                            val buf = ByteArray(8192)
                            var total = 0L
                            while (true) {
                                val n = input.read(buf)
                                if (n <= 0) break
                                total += n
                                if (total > maxBytes) error("文件超过大小上限")
                                out.write(buf, 0, n)
                            }
                        }
                    } ?: error("读不到文件")
                }.isSuccess
            }
            if (!fileOk) {
                building = false
                msg = "导入失败：文件读不出来或超过大小上限"
                return@launch
            }
            val f = java.io.File(DoukPrefs.lutDir(context), name)
            var flexibleNotice: String? = null
            var sourceBytes: ByteArray? = null
            if (isNikon) {
                val bytes = withContext(Dispatchers.IO) {
                    runCatching { f.readBytes() }.getOrNull()
                }
                sourceBytes = bytes
                if (bytes != null) {
                    val reject = runCatching { PictureControlCodec.nikonFileRejection(bytes) }.getOrNull()
                    if (reject != null) {
                        building = false
                        msg = "$name：$reject"
                        return@launch
                    }
                    flexibleNotice = runCatching {
                        PictureControlCodec.flexibleColorWarning(bytes)
                    }.getOrNull()
                }
            }
            val pc = withContext(Dispatchers.IO) {
                if (isNikon) {
                    sourceBytes?.let {
                        PictureControlCodec.fromNikonBytes(
                            it, name.substringBeforeLast('.'), preferFileFallback = false,
                            allowFlexible = true
                        )
                    }
                } else {
                    val lib = runCatching { FilterLibrary.load(context) }.getOrNull()
                    lib?.runtime?.lut("res:$name")?.let { lut ->
                        PictureControlCodec.fromLut(
                            lut, PictureControlCodec.asciiName(name.substringBeforeLast('.'))
                        )
                    }
                }
            }
            files = withContext(Dispatchers.IO) {
                DoukPrefs.importedResources(context).map { it.name }
            }
            building = false
            if (pc == null) {
                msg = "文件已存进资源库，但没有解析出可用曲线"
            } else {
                pickBase(pc, name, sourceBytes)
                msg = buildString {
                    append("已导入「$name」，可以微调后写入 C-$slotIndex")
                    flexibleNotice?.let { append("\n").append(it) }
                }
            }
        }
    }

    val previewPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val bmp = withContext(Dispatchers.IO) { decodeTunePhoto(context, uri) }
            if (bmp != null) previewSrc = bmp
        }
    }

    BackHandler(onBack = onBack)

    val scrollState = rememberScrollState()
    // 写入结果出现在页面最底部；自动滚过去，避免被底栏挡住看不到。
    LaunchedEffect(msg) {
        if (msg.isNotBlank()) {
            kotlinx.coroutines.delay(120)
            scrollState.animateScrollTo(scrollState.maxValue)
        }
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
                Text("导入槽位", style = DoukType.h1, color = DoukColors.textPrimary)
                Text(
                    "写进 C-$slotIndex",
                    fontSize = 11.sp,
                    color = DoukColors.textTertiary
                )
            }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(scrollState)
                .padding(horizontal = DoukSpace.page)
        ) {
            Spacer(modifier = Modifier.height(DoukSpace.xs))

            PcCard {
                PcRow(
                    title = "从手机文件导入",
                    subtitle = "支持 .NP3 / .NCP / .NP2 / .CUBE / .3DL / .LOOK；导入后可微调再写入",
                    value = if (building) "导入中…" else "选择",
                    enabled = !building && !busy
                ) { filePicker.launch("*/*") }
                PcDivider()
                val usable = files.filter {
                    ext(it) in setOf("np3", "ncp", "np2", "cube", "3dl", "look")
                }
                // 文件多时列表会拖得很长；只读每个文件头判断一次 Flexible Color，
                // 1 KiB 以内的 NP3 读条数很便宜，不放到每次 recomposition 里。
                val flexibleNames = remember(files) {
                    files.filter { ext(it) == "np3" }.mapNotNull { name ->
                        val f = runCatching {
                            DoukPrefs.importedResources(context).firstOrNull { it.name == name }
                        }.getOrNull()
                        val bytes = f?.let { runCatching { it.readBytes() }.getOrNull() }
                        if (bytes != null && PictureControlCodec.isFlexibleColor(bytes)) name else null
                    }.toSet()
                }
                if (usable.isNotEmpty() && flexibleNames.isNotEmpty()) {
                    Text(
                        "带「灵活颜色」标签的 NP3 会按完整配方渲染，不再只套一条近似曲线。",
                        fontSize = 11.sp,
                        lineHeight = 16.sp,
                        color = DoukColors.textTertiary,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
                    )
                    PcDivider()
                }
                if (usable.isEmpty()) {
                    Text(
                        "还没有文件。点上面的「从手机文件导入」，选一个 .NP3 / .NCP / .CUBE 文件。",
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
                        color = DoukColors.textTertiary,
                        modifier = Modifier.padding(16.dp)
                    )
                }
                LazyColumn(
                    modifier = Modifier.height(
                        if (usable.size > 4) 300.dp else (usable.size * 62).dp
                    )
                ) {
                    items(usable, key = { it }) { fileName ->
                    TuneChoiceRow(
                        name = fileName,
                        tag = when {
                            fileName in flexibleNames -> "灵活颜色"
                            ext(fileName) in setOf("np3", "ncp", "np2") -> "尼康校准文件"
                            else -> "LUT"
                        },
                        active = baseLabel == fileName
                    ) {
                        building = true
                        msg = ""
                        scope.launch {
                            val loaded = withContext(Dispatchers.IO) {
                                val f = DoukPrefs.importedResources(context)
                                    .firstOrNull { it.name == fileName }
                                var sourceBytes: ByteArray? = null
                                val pc = if (ext(fileName) in setOf("np3", "ncp", "np2")) {
                                    f?.let {
                                        sourceBytes = runCatching { it.readBytes() }.getOrNull()
                                        sourceBytes?.let { b ->
                                            PictureControlCodec.fromNikonBytes(
                                                b,
                                                fileName.substringBeforeLast('.'),
                                                preferFileFallback = false,
                                                allowFlexible = true
                                            )
                                        }
                                    }
                                } else {
                                    val lib = runCatching { FilterLibrary.load(context) }.getOrNull()
                                    lib?.runtime?.lut("res:$fileName")?.let {
                                        PictureControlCodec.fromLut(
                                            it,
                                            PictureControlCodec.asciiName(fileName.substringBeforeLast('.'))
                                        )
                                    }
                                }
                                pc to sourceBytes
                            }
                            building = false
                            val (pc, raw) = loaded
                            if (pc == null) {
                                msg = "这个文件里没有可用曲线"
                            } else {
                                pickBase(pc, fileName, raw)
                                msg = ""
                            }
                        }
                    }
                    PcDivider()
                }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))
            Text("效果预览", style = DoukType.section, color = DoukColors.textSecondary)
            Spacer(modifier = Modifier.height(8.dp))
            PcCard {
                Row(modifier = Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("没调之前", fontSize = 11.sp, color = DoukColors.textTertiary)
                        Spacer(modifier = Modifier.height(4.dp))
                        Thumb(previewSrc)
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text("调整之后", fontSize = 11.sp, color = DoukColors.textTertiary)
                        Spacer(modifier = Modifier.height(4.dp))
                        Thumb(previewOut)
                    }
                }
                PcDivider()
                PcRow(
                    title = "换成自己的照片",
                    subtitle = "用一张照片看微调后的效果，不影响要写入的校准",
                    value = "选择"
                ) { previewPicker.launch("image/*") }
                PcDivider()
                PcRow(
                    title = "恢复内置样片",
                    subtitle = "回到内置的 NEF 实拍样片",
                    value = "样片"
                ) { previewSrc = sample }
            }

            Spacer(modifier = Modifier.height(14.dp))
            Text(
                if (baseLabel.isBlank()) "曲线：还没选底子" else "曲线：$baseLabel",
                style = DoukType.section,
                color = DoukColors.textSecondary
            )
            Spacer(modifier = Modifier.height(8.dp))
            PcCard {
                ComposeCanvas(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(150.dp)
                        .padding(14.dp)
                ) {
                    val w = size.width
                    val h = size.height
                    val grid = DoukColors.divider
                    for (i in 0..4) {
                        val x = w * i / 4f
                        val y = h * i / 4f
                        drawLine(grid, Offset(x, 0f), Offset(x, h), strokeWidth = 1f)
                        drawLine(grid, Offset(0f, y), Offset(w, y), strokeWidth = 1f)
                    }
                    drawLine(
                        grid,
                        Offset(0f, h),
                        Offset(w, 0f),
                        strokeWidth = 2f,
                        pathEffect = androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(10f, 10f))
                    )
                    val c = tuned?.curve ?: return@ComposeCanvas
                    val path = Path()
                    for (i in c.indices) {
                        val x = w * i / (c.size - 1f)
                        val y = h * (1f - c[i].coerceIn(0f, 1f))
                        if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                    }
                    drawPath(path, color = DoukColors.accent, style = Stroke(width = 3f))
                }
                PcDivider()
                TuneSlider("对比度", contrast) { contrast = it }
                TuneSlider("亮度", brightness) { brightness = it }
                TuneSlider("饱和度", saturation) { saturation = it; }
                TuneSlider("锐化", sharp) { sharp = it }
                TuneSlider("清晰度", clarity) { clarity = it }
            }

            Spacer(modifier = Modifier.height(14.dp))
            PcPrimaryButton(
                text = when {
                    building -> "正在生成…"
                    busy || vm.picCtrlBusy -> "正在写入…"
                    tuned == null -> "先选一个底子"
                    !vm.isConnected -> "需先连接相机"
                    else -> "写入 C-$slotIndex"
                },
                enabled = tuned != null && !building && !busy && !vm.picCtrlBusy && vm.isConnected
            ) {
                confirmWrite = true
            }
            if (msg.isNotBlank()) {
                Spacer(modifier = Modifier.height(10.dp))
                Text(msg, fontSize = 12.sp, lineHeight = 18.sp, color = DoukColors.accent)
            }
            Spacer(modifier = Modifier.height(96.dp))
        }
    }

    if (confirmWrite) {
        val pc = tuned
        val flexibleBase = baseNikonBytes?.let { PictureControlCodec.isFlexibleColor(it) } == true
        DoukAlertDialog(
            onDismissRequest = { confirmWrite = false },
            title = { Text(if (flexibleBase) "这是尼康灵活颜色文件" else "写入 C-$slotIndex？") },
            text = {
                Text(
                    if (flexibleBase) {
                        "该文件可能是基于尼康灵活颜色的文件，通过应用导入的色彩可能存在问题，" +
                            "请使用内存卡导入支持的相机。仍要写入 C-$slotIndex 吗？"
                    } else {
                        "会先备份 C-$slotIndex 现在的内容，再写入" +
                            (baseLabel.ifBlank { "微调" }) + "这一版的配方。"
                    }
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmWrite = false
                    if (pc == null) return@TextButton
                    busy = true
                    msg = "正在写入 C-$slotIndex…"
                    vm.importPictureControl(
                        slotIndex,
                        pc,
                        // 没动滑杆就把原文件字节原样发过去；动过才按曲线重建。
                        if (hasEdits) null else baseNikonBytes
                    ) { r ->
                        msg = r
                        busy = false
                        onWritten(r)
                    }
                }) { Text(if (flexibleBase) "继续导入" else "写入", color = DoukColors.accent) }
            },
            dismissButton = {
                TextButton(onClick = { confirmWrite = false }) {
                    Text("取消", color = DoukColors.textSecondary)
                }
            }
        )
    }
}

// ===== 微调页的小部件 =====

@Composable
private fun TuneChoiceRow(
    name: String,
    tag: String,
    active: Boolean,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = DoukSpace.md, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                name,
                fontSize = 13.sp,
                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                color = when {
                    !enabled -> DoukColors.textTertiary
                    active -> DoukColors.accent
                    else -> DoukColors.textPrimary
                }
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(tag, fontSize = 11.sp, color = DoukColors.textTertiary)
        }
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

@Composable
private fun TuneSlider(label: String, value: Float, onChange: (Float) -> Unit) {
    Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(label, fontSize = 12.sp, color = DoukColors.textPrimary, modifier = Modifier.weight(1f))
            Text("%.2f".format(value), fontSize = 12.sp, color = DoukColors.textTertiary)
        }
        Slider(
            value = value,
            onValueChange = onChange,
            valueRange = -2f..2f,
            steps = 15,
            colors = SliderDefaults.colors(
                thumbColor = DoukColors.accent,
                activeTrackColor = DoukColors.accent,
                inactiveTrackColor = DoukColors.surfaceMuted
            )
        )
    }
}

@Composable
private fun Thumb(bmp: Bitmap?) {
    if (bmp == null || bmp.height <= 0) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(64.dp),
            contentAlignment = Alignment.Center
        ) {
            Text("还没选底子", fontSize = 11.sp, color = DoukColors.textTertiary)
        }
        return
    }
    Image(
        bitmap = bmp.asImageBitmap(),
        contentDescription = null,
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(bmp.width.toFloat() / bmp.height)
            .clip(RoundedCornerShape(10.dp)),
        contentScale = ContentScale.Crop
    )
}

// ===== 影调换算 =====

/** 把对比度/亮度折进曲线本身：有曲线时相机不接受对比度、亮度参数，只能改曲线。 */
private fun tuneCurve(base: FloatArray, contrast: Float, brightness: Float): FloatArray {
    val c = (1f + contrast * 0.35f).coerceIn(0.30f, 2.20f)
    val b = brightness * 0.10f
    val out = FloatArray(base.size)
    var floor = 0f
    for (i in base.indices) {
        var y = (base[i] - 0.5f) * c + 0.5f + b
        y = y.coerceIn(0f, 1f)
        if (y < floor) y = floor
        floor = y
        out[i] = y
    }
    out[0] = 0f
    out[out.lastIndex] = 1f
    return out
}

/** 把曲线与饱和度套到预览图上（只在缩略图上算，几百毫秒内）。
 *
 * 相机 RAW 内嵌预览常带 Adobe RGB / Display P3 的 ICC；直接 getPixels 读到的是
 * 广色域数值，再按 sRGB 解释就会偏色。先统一转到 sRGB，再按「亮度保色」处理：
 * 曲线只改亮度，RGB 按同一比例缩放，避免逐通道查表把彩色区域的色相拉开。
 */
internal fun renderTone(src: Bitmap, pc: PictureControl): Bitmap {
    pc.flexible?.let { return it.render(src) }
    return renderTone(src, pc.curve, pc.params.saturation)
}

internal fun renderTone(src: Bitmap, curve: FloatArray, saturation: Float): Bitmap {
    val source = ensureSrgb(src)
    val w = source.width
    val h = source.height
    val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    val lut = IntArray(256) { i ->
        val idx = i.coerceIn(0, curve.lastIndex)
        (curve[idx] * 255f).roundToInt().coerceIn(0, 255)
    }
    val sat = 1f + saturation * 0.35f
    val px = IntArray(w)
    val rowOut = IntArray(w)
    for (y in 0 until h) {
        source.getPixels(px, 0, w, 0, y, w, 1)
        for (x in 0 until w) {
            val c = px[x]
            val a = c ushr 24 and 0xFF
            val r0 = c shr 16 and 0xFF
            val g0 = c shr 8 and 0xFF
            val b0 = c and 0xFF
            // Rec.709 亮度；曲线按亮度查一次，再按比例缩放 RGB。
            val y0 = 0.2126f * r0 + 0.7152f * g0 + 0.0722f * b0
            val y1 = lut[y0.roundToInt().coerceIn(0, 255)].toFloat()
            val gain = if (y0 <= 1f) 0f else (y1 / y0).coerceIn(0f, 4f)
            val r = (r0 * gain).coerceIn(0f, 255f)
            val g = (g0 * gain).coerceIn(0f, 255f)
            val b = (b0 * gain).coerceIn(0f, 255f)
            val gray = 0.2126f * r + 0.7152f * g + 0.0722f * b
            val nr = (gray + (r - gray) * sat).roundToInt().coerceIn(0, 255)
            val ng = (gray + (g - gray) * sat).roundToInt().coerceIn(0, 255)
            val nb = (gray + (b - gray) * sat).roundToInt().coerceIn(0, 255)
            rowOut[x] = (a shl 24) or (nr shl 16) or (ng shl 8) or nb
        }
        out.setPixels(rowOut, 0, w, 0, y, w, 1)
    }
    if (source !== src) source.recycle()
    return out
}

/** 广色域源图先转成 sRGB；已经是 sRGB 就原样返回，避免多一次大图拷贝。 */
private fun ensureSrgb(src: Bitmap): Bitmap {
    if (Build.VERSION.SDK_INT < 26) return src
    val cs = runCatching { src.colorSpace }.getOrNull() ?: return src
    if (runCatching { cs.isSrgb }.getOrDefault(true)) return src
    return runCatching {
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        Canvas(out).drawBitmap(
            src, 0f, 0f,
            Paint(Paint.FILTER_BITMAP_FLAG).apply { colorFilter = null }
        )
        out
    }.getOrDefault(src)
}

/** 内置示例图：天空渐变 + 灰阶条 + 肤色/绿/蓝三块，够看影调与饱和度变化。 */
internal fun buildSampleBitmap(w: Int = 640, h: Int = 420): Bitmap {
    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bmp)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    // 天空
    paint.shader = LinearGradient(
        0f, 0f, 0f, h * 0.62f,
        intArrayOf(GColor.rgb(38, 52, 78), GColor.rgb(120, 142, 168), GColor.rgb(232, 205, 168)),
        floatArrayOf(0f, 0.6f, 1f),
        Shader.TileMode.CLAMP
    )
    canvas.drawRect(RectF(0f, 0f, w.toFloat(), h * 0.62f), paint)
    paint.shader = null

    // 太阳
    paint.color = GColor.rgb(255, 236, 200)
    canvas.drawCircle(w * 0.72f, h * 0.24f, h * 0.09f, paint)

    // 地面
    paint.color = GColor.rgb(56, 50, 44)
    canvas.drawRect(RectF(0f, h * 0.62f, w.toFloat(), h.toFloat()), paint)

    // 灰阶条
    val rampTop = h * 0.66f
    val rampH = h * 0.10f
    for (i in 0 until 11) {
        val v = (i * 255 / 10)
        paint.color = GColor.rgb(v, v, v)
        canvas.drawRect(
            RectF(w * i / 11f, rampTop, w * (i + 1) / 11f, rampTop + rampH),
            paint
        )
    }

    // 色块：肤色、绿、蓝、红
    val colors = intArrayOf(
        GColor.rgb(226, 182, 152),
        GColor.rgb(74, 120, 68),
        GColor.rgb(52, 86, 140),
        GColor.rgb(164, 52, 52)
    )
    val blockTop = rampTop + rampH + 6f
    val bw = w / colors.size.toFloat()
    colors.forEachIndexed { i, c ->
        paint.color = c
        canvas.drawRoundRect(
            RectF(i * bw + 8f, blockTop, (i + 1) * bw - 8f, h.toFloat() - 8f),
            10f, 10f, paint
        )
    }
    return bmp
}

/** 预览照片不超过 720px，几十 MP 的原图也不会顶爆内存。 */
private fun decodeTunePhoto(context: Context, uri: Uri, maxDim: Int = 720): Bitmap? = runCatching {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
    var sample = 1
    while (bounds.outWidth / (sample * 2) >= maxDim || bounds.outHeight / (sample * 2) >= maxDim) sample *= 2
    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
    context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
}.getOrNull()
