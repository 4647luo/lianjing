package com.lutcamera.lutcamerapro.ui.douk

import androidx.compose.foundation.layout.BoxScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * 主窗口内的浮层宿主。
 *
 * 任何玻璃库（Backdrop / Haze）都只能读取同一 Window 里已经画过的内容；Popup / Dialog
 * 在 Android 上是独立 Window，跨不过去，折射层拿不到页面背景，只能退化成一块半透明实色。
 * 参数卡、间隔拍摄、图库来源菜单因此改为挂在 DoukRoot 的同一个 ComposeView 里，
 * 放在 layerBackdrop 源之外、底栏之上，才能真的取到背景做折射。
 */
internal class DoukOverlayHost {
    internal var content: (@Composable BoxScope.() -> Unit)? by mutableStateOf(null)

    fun show(content: @Composable BoxScope.() -> Unit) {
        this.content = content
    }

    fun hide() {
        content = null
    }
}

internal val LocalDoukOverlayHost = androidx.compose.runtime.staticCompositionLocalOf<DoukOverlayHost?> { null }
