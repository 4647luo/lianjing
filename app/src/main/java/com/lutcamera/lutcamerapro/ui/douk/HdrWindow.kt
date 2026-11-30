package com.lutcamera.lutcamerapro.ui.douk

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.View
import android.view.ViewParent
import android.view.Window
import androidx.compose.ui.window.DialogWindowProvider

/**
 * 找到当前这块 Compose 内容真正挂在哪个 Window 上。
 *
 * HDR 显示依赖 `Window.colorMode = COLOR_MODE_HDR`：窗口不切 HDR，ImageView 里的
 * Gainmap 会被 HWUI 跳过，画出来就是 SDR 底图 —— 看起来「HDR 效果没了」。
 *
 * Dialog 里的内容父链上能找到 [DialogWindowProvider]；但编辑器和查看器也可能
 * 直接铺在 Activity 里（或中间多了一层 wrapper），这时要一路退回 Activity.window，
 * 否则永远拿不到 window，也就永远设不了 HDR 模式。
 */
internal fun View.hdrTargetWindow(): Window? {
    var p: ViewParent? = parent
    while (p != null) {
        if (p is DialogWindowProvider) return p.window
        p = p.parent
    }
    var ctx: Context? = context
    while (ctx is ContextWrapper) {
        if (ctx is Activity) return ctx.window
        ctx = ctx.baseContext
    }
    return null
}
