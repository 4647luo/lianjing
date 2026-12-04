package com.lutcamera.lutcamerapro.ui.douk

import android.util.LruCache
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.ImageBitmap

/**
 * 图库缩略图缓存。
 *
 * 之前的实现用 `mutableStateMapOf`：每写入一张，所有读这张 map 的格子都会重组，
 * 快速滚动时等于「每加载一张图刷新一次整屏」。这里改成每个 key 一份独立的
 * MutableState，格子只观察自己那一格，别的格子加载完不会牵动它。
 *
 * 【界面不刷新修复】旧版把 MutableState 本身放进 LRU 条目，淘汰时连 State 对象
 * 一起移除：之后 put 同一个 key 会新建另一个 State，而屏幕上的格子还观察着
 * 被移走的旧对象——位图明明加载好了界面却不更新，只有上下滑动（触发重组）
 * 才显示。现在 State 永久驻留（每个 key 一份，只占几十字节），LRU 只淘汰
 * 位图数据本身：淘汰时把旧 State 置回 null（格子自动回到占位并重新拉），
 * 重新加载时写回同一个 State，观察关系永不断链。
 */
internal object GalleryThumbCache {

    /** 网格缩略图长边，和 GalleryScreen 的 GALLERY_THUMB_SIDE 保持一致。
     *  420 在高 DPI 手机的四列网格里正好被放大，字和截图边缘会发糊；
     *  提到 640 做约 2 倍超采样，再交给高质量缩放上屏。 */
    const val THUMB_SIDE = 640

    private val capacity: Int = run {
        val heap = Runtime.getRuntime().maxMemory()
        val perThumb = THUMB_SIDE.toLong() * THUMB_SIDE * 4L
        // 最多用堆的 1/8；24 张起步（低端机也不会太吃内存），96 张封顶。
        ((heap / 8) / perThumb).toInt().coerceIn(24, 96)
    }

    private val lock = Any()

    /** key -> 永久驻留的可观察状态；value 为 null 表示「还没加载 / 已被 LRU 淘汰」。 */
    private val states = HashMap<String, MutableState<ImageBitmap?>>()

    /** 位图数据的 LRU：只管数据，不持有 State。entryRemoved 时把对应 State 置回 null。 */
    private val lru = object : LruCache<String, ImageBitmap>(capacity) {
        override fun entryRemoved(
            evicted: Boolean,
            key: String,
            oldValue: ImageBitmap,
            newValue: ImageBitmap?
        ) {
            if (evicted && newValue == null) {
                // 淘汰：正在显示这一格的组件观察到 null，回到占位并重新拉取。
                states[key]?.value = null
            }
        }
    }

    /** 取某一格的缩略图状态。同一个 key 永远返回同一个 State 实例，观察关系稳定。 */
    fun stateOf(key: String): State<ImageBitmap?> = synchronized(lock) {
        states.getOrPut(key) { mutableStateOf(null) }
    }

    /** 只读当前值，也计入一次 LRU 访问。 */
    fun peek(key: String): ImageBitmap? = synchronized(lock) { lru.get(key) }

    fun contains(key: String): Boolean = synchronized(lock) { lru.get(key) != null }

    fun put(key: String, bitmap: ImageBitmap) {
        synchronized(lock) {
            lru.put(key, bitmap)
            // 写回「这个 key 专属」的 State：观察它的格子立即重组显示新图。
            states.getOrPut(key) { mutableStateOf(null) }.value = bitmap
        }
    }

    fun clear() {
        synchronized(lock) {
            lru.evictAll()
            states.values.forEach { it.value = null }
            states.clear()
        }
    }

    val size: Int get() = synchronized(lock) { lru.size() }
}
