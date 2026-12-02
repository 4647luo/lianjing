package com.lutcamera.lutcamerapro.ui.douk

import android.app.Activity
import android.app.Dialog
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.lutcamera.lutcamerapro.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 安装满一个月后弹一次「用了一个月，感觉怎么样」+ 赞赏码，之后每 30 天最多一次。
 *
 * 规则：首次提示要在安装满 30 天之后；此后按上次提示时间再隔 30 天。
 * 覆盖升级保留上次提示时间，不会因为更新版本就重新弹。
 * 弹窗是自绘圆角卡片，底部保留「取消 / 保存图片」两个按钮；点空白处或返回键也是取消。
 */
object SupportReminder {
    private const val PROMPT_INTERVAL_MS = 30L * 24 * 60 * 60 * 1000

    /**
     * 如果已到 1 个月周期且本次周期还没提示过，就展示赞赏提示。
     * @return true 表示弹窗已经展示；调用方应等 onDismiss 后再做下一件事，避免两个对话框叠在一起。
     */
    fun showIfDue(activity: Activity, onDismiss: () -> Unit): Boolean {
        if (activity.isFinishing || activity.isDestroyed) return false

        val firstInstall = runCatching {
            activity.packageManager.getPackageInfo(activity.packageName, 0).firstInstallTime
        }.getOrDefault(0L)
        if (firstInstall <= 0L) return false

        val now = System.currentTimeMillis()
        val lastPromptAt = DoukPrefs.lastSupportPromptAt

        // 老版本按「安装满一个月弹一次」提示过：升级后从当前时间重新计 1 个月，避免立刻再弹。
        if (lastPromptAt <= 0L &&
            (DoukPrefs.supportPromptInstall.isNotBlank() || DoukPrefs.lastSupportPromptMonth.isNotBlank())
        ) {
            DoukPrefs.lastSupportPromptAt = now
            return false
        }

        if (!isDue(now, firstInstall, lastPromptAt)) return false

        val qr = runCatching {
            BitmapFactory.decodeResource(activity.resources, R.drawable.lenslink_support_qr)
        }.getOrNull() ?: return false

        // 先记已提示再弹：即使进程随后被杀，也不会重复弹。
        DoukPrefs.lastSupportPromptAt = now

        val density = activity.resources.displayMetrics.density
        val pad = (24 * density).toInt()
        val qrSide = (248 * density).toInt()
        val corner = 26f * density

        val title = TextView(activity).apply {
            text = "用了一个月，感觉怎么样？"
            textSize = 20f
            setTextColor(0xFF16181D.toInt())
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        val message = TextView(activity).apply {
            text = "如果连镜帮到了你，可以请作者喝杯咖啡。赞赏完全自愿，不影响任何功能。"
            textSize = 13.5f
            setLineSpacing(0f, 1.35f)
            setTextColor(0xFF4A4F57.toInt())
        }
        val image = ImageView(activity).apply {
            setImageBitmap(qr)
            scaleType = ImageView.ScaleType.FIT_CENTER
            adjustViewBounds = true
            setBackgroundColor(Color.WHITE)
        }
        val imageHolder = FrameLayout(activity).apply {
            addView(
                image,
                FrameLayout.LayoutParams(qrSide, qrSide, Gravity.CENTER_HORIZONTAL)
            )
        }
        fun actionButton(label: String, background: GradientDrawable, textColor: Int): TextView =
            TextView(activity).apply {
                text = label
                textSize = 15f
                gravity = Gravity.CENTER
                setTextColor(textColor)
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                isClickable = true
                isFocusable = true
                this.background = background
            }

        val cancelButton = actionButton(
            "取消",
            GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 14f * density
                setColor(0xFFF0F2F5.toInt())
            },
            0xFF4A4F57.toInt()
        )
        val saveButton = actionButton(
            "保存图片",
            GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 14f * density
                setColor(0xFF2F6FED.toInt())
            },
            Color.WHITE
        )
        val actions = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(cancelButton, LinearLayout.LayoutParams(0, (48 * density).toInt(), 1f))
            addView(saveButton, LinearLayout.LayoutParams(0, (48 * density).toInt(), 1f).apply {
                marginStart = (10 * density).toInt()
            })
        }

        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = corner
                setColor(Color.WHITE)
            }
            addView(title)
            addView(message, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (10 * density).toInt() })
            addView(imageHolder, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (18 * density).toInt() })
            addView(actions, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (20 * density).toInt() })
        }

        var dismissed = false
        val finish = {
            if (!dismissed) {
                dismissed = true
                onDismiss()
            }
        }

        val dialog = Dialog(activity).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setContentView(content)
            setCancelable(true)
            setCanceledOnTouchOutside(true)
            setOnDismissListener { finish() }
        }
        cancelButton.setOnClickListener { dialog.dismiss() }
        saveButton.setOnClickListener {
            saveToGallery(activity, qr)
            dialog.dismiss()
        }
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            val maxWidth = activity.resources.displayMetrics.widthPixels - (48 * density).toInt()
            setLayout(minOf((340 * density).toInt(), maxWidth), WindowManager.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.CENTER)
            setDimAmount(0.55f)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        }
        return true
    }

    /** 纯时间判断，方便单测：安装满 30 天，且距上次提示满 30 天。 */
    internal fun isDue(now: Long, firstInstall: Long, lastPromptAt: Long): Boolean {
        if (firstInstall <= 0L) return false
        if (now - firstInstall < PROMPT_INTERVAL_MS) return false
        if (lastPromptAt > 0L && now - lastPromptAt < PROMPT_INTERVAL_MS) return false
        return true
    }

    private fun saveToGallery(activity: Activity, qr: Bitmap) {
        val owner = activity as? LifecycleOwner
        val save = {
            val ok = saveSupportQrToGallery(activity, qr)
            activity.runOnUiThread {
                Toast.makeText(
                    activity,
                    if (ok) "赞赏码已保存到相册" else "保存失败，请稍后再试",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        if (owner != null) {
            owner.lifecycleScope.launch {
                withContext(Dispatchers.IO) { save() }
            }
        } else {
            Thread({ save() }, "lianjing-support-save").start()
        }
    }
}
