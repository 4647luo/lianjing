package com.lutcamera.lutcamerapro

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import com.lutcamera.lutcamerapro.ui.douk.DoukRoot
import com.lutcamera.lutcamerapro.ui.douk.SupportReminder
import com.lutcamera.lutcamerapro.ui.douk.UpdateCenter
import com.lutcamera.lutcamerapro.ui.douk.importResourceUris
import com.lutcamera.lutcamerapro.ui.douk.resourceDuplicateNames
import com.lutcamera.lutcamerapro.ui.theme.AppThemeManager
import com.lutcamera.lutcamerapro.ui.theme.LutcameraproTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 全面屏：状态栏 / 导航栏都让内容延伸进去，栏的背景由页面自己画（edge-to-edge）
        WindowCompat.setDecorFitsSystemWindows(window, false)
        // 默认的 enableEdgeToEdge 会给导航条留一层浅色 scrim（部分 ROM 看起来就是一条白带）；
        // 这里显式把两侧 scrim 都设成全透明，手势条只留白色提示线。
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT)
        )
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        window.navigationBarDividerColor = Color.TRANSPARENT
        // MIUI 上仅靠 setDecorFitsSystemWindows 有时仍会把 DecorView 压到 2780，
        // 底部 100px 归系统导航栏，应用自己的浅色 chrome 永远铺不过去。
        // 这里补 legacy layout 标志，让根布局真正画到 2880，底部由 DoukRoot 的
        // 56dp chrome 盖住。
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility =
            android.view.View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
            android.view.View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
            android.view.View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
        window.isNavigationBarContrastEnforced = false
        window.isStatusBarContrastEnforced = false
        hideGestureNavigationBar()
        // 初始化黑白主题持久化配置（默认浅色白色苹果风格）
        AppThemeManager.init(this)
        // 主题、日志、设置都已在 DoukApplication 里初始化；这里只补 Activity 生命周期埋点
        Timber.i("MainActivity onCreate")

        setContent {
            LutcameraproTheme {
                DoukRoot()
            }
        }
        // 从文件管理器或聊天软件「分享到连镜」进来的文件，落到资源库后再提示。
        importSharedFiles(intent)
        // 启动顺序：安装满一个月且本周期没提示过，就先弹一次赞赏提示，关掉后再检查更新；
        // 其余情况（未满一个月、本周期已提示过）直接检查更新。两个对话框不叠在一起。
        lifecycleScope.launch {
            val supportShown = SupportReminder.showIfDue(this@MainActivity) {
                lifecycleScope.launch {
                    UpdateCenter.checkOnLaunch(this@MainActivity)
                }
            }
            if (!supportShown) {
                UpdateCenter.checkOnLaunch(this@MainActivity)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // 从后台回来、或用户上滑临时唤出导航条后，再把手势条收回去，保持底部背景连续。
        hideGestureNavigationBar()
    }

    /**
     * singleTask 下再次点图标或用 USB 插入唤起时不会新建 Activity，
     * 这里接住新 Intent，避免旧实例的 PTP/蓝牙/FTP 会话被第二个界面顶掉。
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        importSharedFiles(intent)
    }

    /**
     * ACTION_SEND / ACTION_SEND_MULTIPLE：把分享进来的文件直接复制进资源库。
     * 只接收能在资源库识别的类型（NP3/NCP/NP2/LUT/ZIP），其余交给 [importResourceUris] 过滤。
     */
    private fun importSharedFiles(intent: Intent?) {
        if (intent == null) return
        if (intent.action != Intent.ACTION_SEND && intent.action != Intent.ACTION_SEND_MULTIPLE) return
        val uris = ArrayList<Uri>()
        if (intent.action == Intent.ACTION_SEND_MULTIPLE) {
            intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris.addAll(it) }
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)?.let { uris.add(it) }
        }
        val clip = intent.clipData
        if (uris.isEmpty() && clip != null) {
            for (i in 0 until clip.itemCount) clip.getItemAt(i)?.uri?.let { uris.add(it) }
        }
        if (uris.isEmpty()) return
        // 同一个 Intent 在 onCreate / onNewIntent 只消费一次，避免旋转或重进重复导入。
        intent.removeExtra(Intent.EXTRA_STREAM)
        intent.clipData = null
        lifecycleScope.launch {
            val duplicates = withContext(Dispatchers.IO) {
                resourceDuplicateNames(this@MainActivity, uris)
            }
            fun doImport() {
                lifecycleScope.launch {
                    val result = withContext(Dispatchers.IO) {
                        importResourceUris(this@MainActivity, uris)
                    }
                    val text = buildString {
                        append("已导入资源库：${result.imported} 个")
                        if (result.filtered > 0) append("，跳过 ${result.filtered} 个不支持的文件")
                        if (result.failed > 0) append("，${result.failed} 个读取失败")
                        if (result.flexible > 0) append("；其中 ${result.flexible} 个灵活颜色只能部分写入机身")
                    }
                    Toast.makeText(this@MainActivity, text, Toast.LENGTH_LONG).show()
                    Timber.i("MainActivity share import: %s", text)
                }
            }
            if (duplicates.isEmpty()) {
                doImport()
            } else {
                // 分享进来的文件名和资源库里的重了：先问一句，确认后保留两份、不覆盖。
                val preview = duplicates.take(3).joinToString("、")
                val more = if (duplicates.size > 3) " 等 ${duplicates.size} 个" else ""
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("资源库已有同名文件")
                    .setMessage(
                        "发现同名文件：$preview$more。\n\n" +
                            "继续导入会保留两份：旧文件原样不动，新文件自动编号。"
                    )
                    .setPositiveButton("继续导入") { _, _ -> doImport() }
                    .setNegativeButton("取消", null)
                    .show()
            }
        }
    }


    private fun hideGestureNavigationBar() {
        val gestureNavigation = runCatching {
            android.provider.Settings.Secure.getInt(contentResolver, "navigation_mode", 0) == 2
        }.getOrDefault(false)
        if (!gestureNavigation) return
        WindowCompat.getInsetsController(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.navigationBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }
}
