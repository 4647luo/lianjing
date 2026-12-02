package com.lutcamera.lutcamerapro.ui.douk

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.lutcamera.lutcamerapro.ui.screens.connect.nikon.NikonViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 「设置 → 相机风格 → 优化校准」主页面。
 *
 * 只做两件事：读机身 C-1~C-9、对选中的槽做操作。
 * 点某个槽位后出现「导入预设 / 导入槽位 / 还原 / 删除」，
 * 真正选风格与微调都放到独立的 PicCtrlTunePage 里。
 */
@Composable
internal fun PicCtrlPage(vm: NikonViewModel, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var targetSlot by remember { mutableIntStateOf(1) }
    var tuneSlot by remember { mutableIntStateOf(0) }
    var msg by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var confirmErase by remember { mutableStateOf(false) }
    var slotAction by remember { mutableStateOf<PicSlotAction?>(null) }

    val slots = vm.picCtrlSlotInfos

    LaunchedEffect(Unit) {
        if (vm.isConnected && slots.isEmpty()) vm.loadPicCtrlSlots()
    }
    BackHandler(onBack = onBack)

    // 导入预设：直接选优化校准文件写进当前槽（不进微调）
    val presetPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val name = displayNameOf(context, uri) ?: "preset.np3"
        val e = ext(name)
        if (e !in setOf("np3", "ncp", "np2", "cube", "3dl", "look")) {
            msg = "只支持 .NP3 / .NCP / .NP2 / .cube / .3dl / .look"
            return@rememberLauncherForActivityResult
        }
        busy = true
        msg = "正在读取 $name…"
        val slot = targetSlot
        scope.launch {
            val fileOk = withContext(Dispatchers.IO) {
                runCatching {
                    val f = java.io.File(DoukPrefs.lutDir(context), name)
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        f.outputStream().use { out -> input.copyTo(out) }
                    } ?: error("读不到文件")
                }.isSuccess
            }
            if (!fileOk) {
                busy = false
                msg = "导入失败：这个文件读不出来"
                return@launch
            }
            val pc = withContext(Dispatchers.IO) {
                val f = java.io.File(DoukPrefs.lutDir(context), name)
                if (e in setOf("np3", "ncp", "np2")) {
                    PictureControlCodec.fromNikonFile(
                        f, PictureControlCodec.asciiName(name.substringBeforeLast('.'))
                    )
                } else {
                    val lib = runCatching { FilterLibrary.load(context) }.getOrNull()
                    lib?.runtime?.lut("res:$name")?.let { lut ->
                        PictureControlCodec.fromLut(
                            lut, PictureControlCodec.asciiName(name.substringBeforeLast('.'))
                        )
                    }
                }
            }
            if (pc == null) {
                if (e in setOf("np3", "ncp", "np2")) {
                    val raw = withContext(Dispatchers.IO) {
                        runCatching { java.io.File(DoukPrefs.lutDir(context), name).readBytes() }.getOrNull()
                    }
                    if (raw != null && raw.size >= 392) {
                        busy = true
                        msg = "文件不是 614 配方，按原样写入 C-$slot…"
                        vm.importRawPictureControl(slot, raw, name) { r -> msg = r; busy = false }
                        return@launch
                    }
                }
                busy = false
                msg = "文件已存进资源库，但里面没有可用的曲线（可能是不带曲线的 NCP）"
                return@launch
            }
            msg = "已解析「${pc.name}」，正在写入 C-$slot…"
            vm.importPictureControl(slot, pc) { r ->
                msg = r
                busy = false
            }
        }
    }

    if (tuneSlot > 0) {
        PicCtrlTunePage(
            vm = vm,
            slotIndex = tuneSlot,
            onBack = { tuneSlot = 0 },
            onWritten = { r -> msg = r }
        )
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
            Text("优化校准", style = DoukType.h1, color = DoukColors.textPrimary)
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = DoukSpace.page)
        ) {
            Spacer(modifier = Modifier.height(DoukSpace.sm))

            PcCard {
                PcRow(
                    title = "机身自定义槽位",
                    subtitle = "读取 C-1 ~ C-9；真正操作时才弹出槽位选择",
                    value = if (vm.picCtrlBusy) "读取中…" else "读取",
                    enabled = vm.isConnected && !vm.picCtrlBusy
                ) { vm.loadPicCtrlSlots() }
                PcDivider()
                Text(
                    if (slots.isEmpty()) "还没有读到槽位，点上面「读取」同步机身状态。"
                    else "已读取 ${slots.size} 个槽位 · ${slots.count { !it.empty }} 个已写入",
                    fontSize = 12.sp,
                    lineHeight = 18.sp,
                    color = DoukColors.textTertiary,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp)
                )
            }

            Spacer(modifier = Modifier.height(16.dp))
            Text(
                "槽位操作",
                style = DoukType.section,
                color = DoukColors.textSecondary
            )
            Spacer(modifier = Modifier.height(8.dp))
            PcCard {
                PcRow(
                    title = "导入预设",
                    subtitle = "先选 C-1 ~ C-9，再选择文件写入",
                    value = "选择",
                    enabled = vm.isConnected && !busy
                ) { slotAction = PicSlotAction.Preset }
                PcDivider()
                PcRow(
                    title = "导入槽位",
                    subtitle = "先选 C-1 ~ C-9，再微调内置校准或导入文件",
                    value = "微调",
                    enabled = vm.isConnected && !busy
                ) { slotAction = PicSlotAction.Tune }
                PcDivider()
                PcRow(
                    title = "删除槽位",
                    subtitle = "先选 C-1 ~ C-9，确认后清空",
                    value = "删除",
                    enabled = vm.isConnected && !busy
                ) { slotAction = PicSlotAction.Erase }
            }

            if (msg.isNotBlank()) {
                Spacer(modifier = Modifier.height(12.dp))
                Text(msg, fontSize = 12.sp, lineHeight = 18.sp, color = DoukColors.accent)
            }
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                "曲线写不出色相与色温，黑白与冷暖倾向需要机身白平衡配合",
                fontSize = 11.sp,
                color = DoukColors.textTertiary
            )
            Spacer(modifier = Modifier.height(96.dp))
        }
    }

    slotAction?.let { action ->
        AlertDialog(
            onDismissRequest = { slotAction = null },
            title = {
                Text(
                    when (action) {
                        PicSlotAction.Preset -> "导入预设到哪个槽位？"
                        PicSlotAction.Tune -> "微调并写入哪个槽位？"
                        PicSlotAction.Erase -> "删除哪个槽位？"
                    }
                )
            },
            text = {
                Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                    (1..9).forEach { index ->
                        val info = slots.firstOrNull { it.index == index }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    targetSlot = index
                                    msg = ""
                                    slotAction = null
                                    when (action) {
                                        PicSlotAction.Preset -> presetPicker.launch("*/*")
                                        PicSlotAction.Tune -> tuneSlot = index
                                        PicSlotAction.Erase -> confirmErase = true
                                    }
                                }
                                .padding(vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "C-$index",
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = DoukColors.textPrimary,
                                modifier = Modifier.width(48.dp)
                            )
                            Text(
                                when {
                                    info == null -> "未读取"
                                    info.empty -> "空槽"
                                    else -> info.name.ifBlank { "未命名" }
                                },
                                fontSize = 13.sp,
                                color = if (info?.empty == false) DoukColors.textPrimary
                                else DoukColors.textTertiary,
                                modifier = Modifier.weight(1f)
                            )
                            Icon(
                                Icons.Rounded.ChevronRight,
                                contentDescription = null,
                                tint = DoukColors.textTertiary,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                        if (index != 9) PcDivider()
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { slotAction = null }) {
                    Text("取消", color = DoukColors.textSecondary)
                }
            }
        )
    }

    if (confirmErase) {
        AlertDialog(
            onDismissRequest = { confirmErase = false },
            title = { Text("删除 C-$targetSlot？") },
            text = { Text("这个自定义槽会被清空，机身菜单里回到空槽。以后要恢复只能重新导入预设。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmErase = false
                    busy = true
                    msg = "正在清空 C-$targetSlot…"
                    vm.erasePicCtrlSlot(targetSlot) { r -> msg = r; busy = false }
                }) { Text("删除", color = DoukColors.danger) }
            },
            dismissButton = {
                TextButton(onClick = { confirmErase = false }) {
                    Text("取消", color = DoukColors.textSecondary)
                }
            }
        )
    }
}

private enum class PicSlotAction { Preset, Tune, Erase }

// ===== 公共小部件（微调页也用） =====

@Composable
internal fun PcCard(content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(DoukShapes.cardSmall)
            .doukFlatSurface(DoukShapes.cardSmall)
    ) { content() }
}

@Composable
internal fun PcRow(
    title: String,
    subtitle: String,
    value: String? = null,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = DoukSpace.md, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                title,
                style = DoukType.body,
                fontWeight = FontWeight.Medium,
                color = if (enabled) DoukColors.textPrimary else DoukColors.textTertiary
            )
            if (subtitle.isNotBlank()) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(subtitle, style = DoukType.caption, color = DoukColors.textSecondary)
            }
        }
        if (value != null) {
            Text(value, fontSize = 12.sp, color = DoukColors.textTertiary, modifier = Modifier.padding(end = 6.dp))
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
internal fun PcDivider() {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = DoukSpace.md)
            .height(1.dp)
            .background(DoukColors.divider)
    )
}

@Composable
internal fun PcPill(text: String, active: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(percent = 50))
            .background(if (active) DoukColors.accent else DoukColors.surfaceMuted)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        Text(
            text,
            fontSize = 13.sp,
            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
            color = if (active) Color.White else DoukColors.textSecondary
        )
    }
}

@Composable
internal fun PcPrimaryButton(text: String, enabled: Boolean, onClick: () -> Unit) {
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

@Composable
internal fun RowScope.PcGhostButton(
    text: String,
    enabled: Boolean = true,
    danger: Boolean = false,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .weight(1f)
            .clip(RoundedCornerShape(percent = 50))
            .background(if (danger) DoukColors.dangerSoft else DoukColors.surfaceMuted)
            .then(if (enabled) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(vertical = 12.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            color = when {
                !enabled -> DoukColors.textTertiary
                danger -> DoukColors.danger
                else -> DoukColors.textSecondary
            }
        )
    }
}

internal fun ext(name: String): String = name.substringAfterLast('.', "").lowercase()

/** 取系统文件选择器里的原始文件名（含扩展名），拿不到就返回 null。 */
internal fun displayNameOf(context: Context, uri: Uri): String? = runCatching {
    context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
        if (idx >= 0 && cursor.moveToFirst()) cursor.getString(idx) else null
    }
}.getOrNull()
