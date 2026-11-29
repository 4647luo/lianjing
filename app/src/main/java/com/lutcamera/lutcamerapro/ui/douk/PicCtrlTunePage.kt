package com.lutcamera.lutcamerapro.ui.douk

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color as GColor
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.net.Uri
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

    var mode by remember { mutableIntStateOf(0) } // 0 内置 1 文件 2 滤镜 3 照片
    var base by remember { mutableStateOf<PictureControl?>(null) }
    var baseLabel by remember { mutableStateOf("") }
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
    fun pickBase(pc: PictureControl?, label: String) {
        base = pc
        baseLabel = label
        contrast = 0f
        brightness = 0f
        saturation = 0f
        sharp = 0f
        clarity = 0f
    }

    LaunchedEffect(Unit) {
        sample = withContext(Dispatchers.Default) { buildSampleBitmap() }
        if (previewSrc == null) previewSrc = sample
        files = withContext(Dispatchers.IO) {
            DoukPrefs.importedResources(context).map { it.name }
        }
        if (vm.isConnected && vm.builtinPcInfos.isEmpty()) vm.loadBuiltinPcs()
    }

    val tuned = remember(base, contrast, brightness, saturation, sharp, clarity) {
        base?.let { b ->
            val curve = tuneCurve(b.curve, contrast, brightness)
            b.copy(
                name = PictureControlCodec.asciiName("TUNE_C$slotIndex"),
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
        previewOut = withContext(Dispatchers.Default) { renderTone(src, out.curve, saturation) }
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

    val previewPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val bmp = withContext(Dispatchers.IO) { decodeTunePhoto(context, uri) }
            if (bmp != null) previewSrc = bmp
        }
    }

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
                .verticalScroll(rememberScrollState())
                .padding(horizontal = DoukSpace.page)
        ) {
            Spacer(modifier = Modifier.height(DoukSpace.xs))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PcPill("内置", mode == 0) { mode = 0 }
                PcPill("文件", mode == 1) { mode = 1 }
                PcPill("滤镜", mode == 2) { mode = 2 }
                PcPill("照片", mode == 3) { mode = 3 }
            }
            Spacer(modifier = Modifier.height(10.dp))

            PcCard {
                when (mode) {
                    0 -> {
                        if (vm.builtinPcInfos.isEmpty()) {
                            PcRow(
                                title = if (vm.isConnected) "读取内置校准" else "需先连接相机",
                                subtitle = "从机身读 11 个内置优化校准的参数与曲线",
                                value = if (vm.picCtrlBusy) "读取中…" else "读取",
                                enabled = vm.isConnected && !vm.picCtrlBusy
                            ) { vm.loadBuiltinPcs() }
                        } else {
                            // 内置档位改成下拉选择：11 行列表要点开长滚动，选完还要再滑回来调整；
                            // 下拉只占一行，选完立刻在下面拖动滑块做微调。
                            var expanded by remember { mutableStateOf(false) }
                            fun builtinTag(info: NikonViewModel.BuiltinPcInfo): String = when {
                                info.pc == null && info.item in setOf(4, 9, 0x0A) ->
                                    "单色项：曲线做不出黑白，暂不支持"
                                info.pc == null -> "机身未返回数据，暂不可用"
                                info.bytes >= PictureControlCodec.PAYLOAD_SIZE ->
                                    "机身内置 · ${info.bytes} 字节"
                                else -> "机身内置 · App 近似曲线（相机不给曲线）"
                            }
                            val current = vm.builtinPcInfos.firstOrNull { it.name == baseLabel }
                            Box {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable { expanded = true }
                                        .padding(horizontal = 16.dp, vertical = 14.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            current?.name ?: "选择内置优化校准",
                                            fontSize = 14.sp,
                                            color = if (current != null) DoukColors.textPrimary else DoukColors.textSecondary
                                        )
                                        Spacer(modifier = Modifier.height(3.dp))
                                        Text(
                                            current?.let { builtinTag(it) } ?: "从机身 11 档内置里选一个，再往下微调",
                                            fontSize = 11.sp,
                                            color = DoukColors.textTertiary
                                        )
                                    }
                                    Text("▾", fontSize = 16.sp, color = DoukColors.textTertiary)
                                }
                                DropdownMenu(
                                    expanded = expanded,
                                    onDismissRequest = { expanded = false }
                                ) {
                                    vm.builtinPcInfos.forEach { info ->
                                        DropdownMenuItem(
                                            enabled = info.pc != null,
                                            text = {
                                                Column {
                                                    Text(
                                                        info.name,
                                                        fontSize = 14.sp,
                                                        color = if (info.pc != null) DoukColors.textPrimary
                                                        else DoukColors.textTertiary
                                                    )
                                                    Text(
                                                        builtinTag(info),
                                                        fontSize = 10.sp,
                                                        color = DoukColors.textTertiary
                                                    )
                                                }
                                            },
                                            onClick = {
                                                pickBase(info.pc, info.name)
                                                expanded = false
                                            }
                                        )
                                    }
                                }
                            }
                            if (current != null && current.pc == null) {
                                PcDivider()
                                Text(
                                    "这一档相机没有返回可用的校准数据，换其它档再试。",
                                    fontSize = 11.sp,
                                    color = DoukColors.textTertiary,
                                    modifier = Modifier.padding(16.dp)
                                )
                            }
                        }
                    }
                    1 -> {
                        val usable = files.filter {
                            ext(it) in setOf("np3", "ncp", "np2", "cube", "3dl", "look")
                        }
                        if (usable.isEmpty()) {
                            Text(
                                "还没有导入文件。可以用资源管理导入，或回到上一页用「导入预设」。",
                                fontSize = 12.sp,
                                color = DoukColors.textTertiary,
                                modifier = Modifier.padding(16.dp)
                            )
                        }
                        usable.forEach { fileName ->
                            TuneChoiceRow(
                                name = fileName,
                                tag = if (ext(fileName) in setOf("np3", "ncp", "np2")) "尼康校准文件" else "LUT",
                                active = baseLabel == fileName
                            ) {
                                building = true
                                msg = ""
                                scope.launch {
                                    val pc = withContext(Dispatchers.IO) {
                                        val f = DoukPrefs.importedResources(context)
                                            .firstOrNull { it.name == fileName }
                                        if (ext(fileName) in setOf("np3", "ncp", "np2")) {
                                            f?.let {
                                                PictureControlCodec.fromNikonFile(
                                                    it,
                                                    PictureControlCodec.asciiName(fileName.substringBeforeLast('.'))
                                                )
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
                                    }
                                    building = false
                                    if (pc == null) {
                                        msg = "这个文件里没有可用曲线"
                                    } else {
                                        pickBase(pc, fileName)
                                        msg = ""
                                    }
                                }
                            }
                            PcDivider()
                        }
                    }
                    2 -> {
                        TUNE_FILTER_ASCII.keys.forEach { name ->
                            TuneChoiceRow(
                                name = name,
                                tag = "App 内置滤镜",
                                active = baseLabel == name
                            ) {
                                val look = FILTER_LOOKS[name] ?: return@TuneChoiceRow
                                pickBase(
                                    PictureControlCodec.fromLook(
                                        TUNE_FILTER_ASCII[name] ?: "LENS",
                                        look.exposure, look.contrast, look.saturation, look.fade
                                    ),
                                    name
                                )
                                msg = ""
                            }
                            PcDivider()
                        }
                    }
                    else -> {
                        PcRow(
                            title = if (sourcePhoto == null) "选一张照片" else "换一张照片",
                            subtitle = "按这张照片的明暗分布取基础影调",
                            value = "选择"
                        ) { photoPicker.launch("image/*") }
                        PcDivider()
                        Box(modifier = Modifier.padding(top = 4.dp)) {
                            TuneSlider("照片强度", strength) { v ->
                                strength = v
                                val bmp = sourcePhoto ?: return@TuneSlider
                                previewSrc = bmp
                                pickBase(
                                    PictureControlCodec.fromPhoto(bmp, "LENS_PHOTO", strength),
                                    "参考照片"
                                )
                            }
                        }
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
                    title = "恢复示例图",
                    subtitle = "回到内置的灰阶与色彩示例",
                    value = "示例"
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
        AlertDialog(
            onDismissRequest = { confirmWrite = false },
            title = { Text("写入 C-$slotIndex？") },
            text = {
                Text(
                    "会先备份 C-$slotIndex 现在的内容，再写入" +
                        (baseLabel.ifBlank { "微调" }) + "这一版的配方。"
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmWrite = false
                    if (pc == null) return@TextButton
                    busy = true
                    msg = "正在写入 C-$slotIndex…"
                    vm.importPictureControl(slotIndex, pc) { r ->
                        msg = r
                        busy = false
                        onWritten(r)
                    }
                }) { Text("写入", color = DoukColors.accent) }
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

/** 把曲线与饱和度套到预览图上（只在缩略图上算，几百毫秒内）。 */
private fun renderTone(src: Bitmap, curve: FloatArray, saturation: Float): Bitmap {
    val w = src.width
    val h = src.height
    val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    val lut = IntArray(256) { i ->
        val idx = i.coerceIn(0, curve.lastIndex)
        (curve[idx] * 255f).roundToInt().coerceIn(0, 255)
    }
    val sat = 1f + saturation * 0.35f
    val px = IntArray(w)
    val rowOut = IntArray(w)
    for (y in 0 until h) {
        src.getPixels(px, 0, w, 0, y, w, 1)
        for (x in 0 until w) {
            val c = px[x]
            val a = c ushr 24 and 0xFF
            val r = lut[c shr 16 and 0xFF]
            val g = lut[c shr 8 and 0xFF]
            val b = lut[c and 0xFF]
            val gray = 0.299f * r + 0.587f * g + 0.114f * b
            val nr = (gray + (r - gray) * sat).roundToInt().coerceIn(0, 255)
            val ng = (gray + (g - gray) * sat).roundToInt().coerceIn(0, 255)
            val nb = (gray + (b - gray) * sat).roundToInt().coerceIn(0, 255)
            rowOut[x] = (a shl 24) or (nr shl 16) or (ng shl 8) or nb
        }
        out.setPixels(rowOut, 0, w, 0, y, w, 1)
    }
    return out
}

/** 内置示例图：天空渐变 + 灰阶条 + 肤色/绿/蓝三块，够看影调与饱和度变化。 */
private fun buildSampleBitmap(w: Int = 640, h: Int = 420): Bitmap {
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
