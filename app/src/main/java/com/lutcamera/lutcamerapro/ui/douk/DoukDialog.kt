package com.lutcamera.lutcamerapro.ui.douk

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import kotlinx.coroutines.launch

/**
 * 全站统一弹窗外观。
 *
 * Compose 的 Dialog 是独立 Window，拿不到主窗口的 Backdrop，所以这里不再做
 * 真实折射，而是用「半透明底色 + 顶部高光 + 细描边 + 投影」模拟磨砂玻璃；
 * 透明度与模糊强度跟随「设置 → 外观 → 高级材质」的模糊滑杆。
 */
internal fun Modifier.doukDialogSurface(
    shape: Shape,
    forceLight: Boolean? = null
): Modifier {
    if (!DoukColors.glass) {
        val solid = if (forceLight == false) Color(0xFF16181C) else DoukColors.surface
        return clip(shape).background(solid, shape)
    }
    val light = forceLight ?: !DoukColors.isDark
    val base = if (light) Color(0xFFF8FAFD) else Color(0xFF15171C)
    // 模糊越大，玻璃越「厚」一点，避免完全透明时文字失去承托。
    // 用户要求弹窗再实一点：0.70~0.88 在橙色大按钮上方仍会透出明显色块，
    // 现在提到 0.94~0.98，只保留很轻的玻璃层次。
    val fillAlpha = (0.94f + DoukColors.materialBlur / 40f * 0.04f).coerceIn(0.94f, 0.98f)
    val topHighlight = Color.White.copy(alpha = if (light) 0.34f else 0.12f)
    val bottomHighlight = Color.White.copy(alpha = if (light) 0.06f else 0.03f)
    val edge = Color.White.copy(alpha = if (light) 0.72f else 0.22f)
    return clip(shape)
        .background(base.copy(alpha = fillAlpha), shape)
        .background(
            Brush.verticalGradient(
                listOf(topHighlight, Color.Transparent, bottomHighlight)
            ),
            shape
        )
        .border(
            1.dp,
            Brush.linearGradient(listOf(edge, Color.White.copy(alpha = 0.05f))),
            shape
        )
}

/**
 * 把退场动画挂到 Dialog 自己的 Window。
 *
 * Compose Dialog 在父级状态变成 false 时会立刻 remove Window，内容里的
 * AnimatedVisibility 只来得及播入场、来不及播退场；WindowAnimation 由
 * WindowManager 在 remove 时继续跑完，所以点遮罩、点取消、点确认、按返回
 * 都会有一致的小幅淡出。所有自绘 Dialog（含底部面板）共用这个入口。
 */
@Composable
internal fun DoukDialogWindowAnimations(styleRes: Int) {
    val view = LocalView.current
    LaunchedEffect(view, styleRes) {
        val provider = generateSequence(view.parent) { it.parent }
            .filterIsInstance<DialogWindowProvider>()
            .firstOrNull()
        provider?.window?.setWindowAnimations(styleRes)
    }
}

/**
 * 统一玻璃弹窗，参数与 Material3 AlertDialog 对齐，调用处只需把名字换掉。
 * 入场有弹簧缩放 + 淡入，关闭交给 WindowAnimation，避免遮罩硬切。
 */
@Composable
internal fun DoukAlertDialog(
    onDismissRequest: () -> Unit,
    confirmButton: (@Composable () -> Unit)? = null,
    modifier: Modifier = Modifier,
    dismissButton: (@Composable () -> Unit)? = null,
    icon: (@Composable () -> Unit)? = null,
    title: (@Composable () -> Unit)? = null,
    text: (@Composable () -> Unit)? = null,
    shape: Shape = RoundedCornerShape(24.dp),
    containerColor: Color = Color.Unspecified,
    titleContentColor: Color = Color.Unspecified,
    textContentColor: Color = Color.Unspecified,
    tonalElevation: Dp = 0.dp,
    properties: DialogProperties = DialogProperties(
        usePlatformDefaultWidth = false,
        decorFitsSystemWindows = false
    )
) {
    val progress = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    var closing by remember { mutableStateOf(false) }

    // 关闭前先把卡片和遮罩退场播完，再通知调用方移除 Dialog。
    // 否则 Compose 会在状态置 false 的当帧 remove Window，卡片直接消失，只剩窗口遮罩淡出。
    fun requestClose() {
        if (closing) return
        closing = true
        scope.launch {
            progress.animateTo(
                targetValue = 0f,
                animationSpec = tween(durationMillis = 150, easing = FastOutLinearInEasing)
            )
            onDismissRequest()
        }
    }

    LaunchedEffect(Unit) {
        progress.animateTo(
            targetValue = 1f,
            animationSpec = spring(
                dampingRatio = 0.74f,
                stiffness = Spring.StiffnessMediumLow
            )
        )
    }

    val explicitContainer = containerColor != Color.Unspecified
    val forceLight = when {
        explicitContainer -> containerColor.luminance() > 0.5f
        else -> null
    }
    val contentColor = when (forceLight) {
        true -> Color(0xFF101114)
        false -> Color.White
        null -> DoukColors.textPrimary
    }
    val titleColor = when {
        titleContentColor != Color.Unspecified -> titleContentColor
        containerColor == Color.White -> Color(0xFF101114)
        else -> contentColor
    }
    val bodyColor = when {
        textContentColor != Color.Unspecified -> textContentColor
        containerColor == Color.White -> Color(0xFF333333)
        else -> contentColor
    }

    Dialog(onDismissRequest = { requestClose() }, properties = properties) {
        DoukDialogWindowAnimations(com.lutcamera.lutcamerapro.R.style.DoukDialogWindowAnimation)
        Box(modifier = Modifier.fillMaxSize()) {
            val scrimInteraction = remember { MutableInteractionSource() }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.20f * progress.value))
                    .clickable(
                        interactionSource = scrimInteraction,
                        indication = null
                    ) { requestClose() }
            )
            val cardModifier = modifier
                .align(Alignment.Center)
                .padding(horizontal = 24.dp)
                .widthIn(max = 560.dp)
                .graphicsLayer {
                    alpha = progress.value
                    val scale = 0.90f + 0.10f * progress.value
                    scaleX = scale
                    scaleY = scale
                    translationY = (1f - progress.value) * 26.dp.toPx()
                }
                .shadow(
                    elevation = 28.dp,
                    shape = shape,
                    clip = false,
                    ambientColor = Color(0x22000000),
                    spotColor = Color(0x33000000)
                )
                .doukDialogSurface(shape, forceLight)
                .padding(horizontal = 24.dp, vertical = 22.dp)

            CompositionLocalProvider(LocalContentColor provides contentColor) {
                Column(modifier = cardModifier) {
                    icon?.let {
                        Box(modifier = Modifier.padding(bottom = 10.dp)) { it() }
                    }
                    title?.let {
                        CompositionLocalProvider(LocalContentColor provides titleColor) {
                            ProvideTextStyle(MaterialTheme.typography.titleMedium) { it() }
                        }
                        Spacer(modifier = Modifier.height(10.dp))
                    }
                    text?.let {
                        CompositionLocalProvider(LocalContentColor provides bodyColor) {
                            ProvideTextStyle(MaterialTheme.typography.bodyMedium) { it() }
                        }
                    }
                    if (confirmButton != null || dismissButton != null) {
                        Spacer(modifier = Modifier.height(16.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            dismissButton?.let {
                                val dismissInteraction = remember { MutableInteractionSource() }
                                Box {
                                    it()
                                    // 盖一层透明热区：取消按钮的点击统一走 requestClose，
                                    // 先把退场播完，再让调用方把弹窗状态置 false。
                                    Box(
                                        modifier = Modifier
                                            .matchParentSize()
                                            .clickable(
                                                interactionSource = dismissInteraction,
                                                indication = null
                                            ) { requestClose() }
                                    )
                                }
                            }
                            confirmButton?.let {
                                if (dismissButton != null) Spacer(modifier = Modifier.width(6.dp))
                                it()
                            }
                        }
                    }
                }
            }
        }
    }
}
