package com.lutcamera.lutcamerapro.ui.douk

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.view.Surface
import android.view.TextureView
import android.widget.FrameLayout
import java.io.File

/**
 * 看图页 / 片段选择弹窗共用的视频播放器：TextureView + MediaPlayer。
 *
 * 为什么不用 VideoView：VideoView 内部是 SurfaceView，会把自己那块区域「挖空」，
 * 盖在照片或弹窗上时会透出窗口底色。TextureView 参与视图合成，可以叠在任何背景上。
 *
 * 与 LiveClipView 的区别：这个是「正常播放器」——有声、可暂停、可 seek、可循环某一段，
 * 不需要长按预热那一套静音逻辑。
 */
internal class InlineVideoView(context: Context) : FrameLayout(context) {

    private val texture: TextureView = TextureView(context).apply {
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
    }

    private var player: MediaPlayer? = null
    private var surface: Surface? = null
    private var pendingPath: String? = null
    private var prepared = false
    private var wantPlay = true
    private var durationMs = 0
    private var videoW = 0
    private var videoH = 0
    private var rotationDeg = 0
    private var frameW = 0
    private var frameH = 0

    /** -1 表示不循环；否则播到 loopEnd 就回到 loopStart。 */
    var loopStartMs = -1
    var loopEndMs = -1

    /** (时长, 转正后的宽, 转正后的高) */
    var onReady: ((Int, Int, Int) -> Unit)? = null
    /** (当前位置, 总时长)，约 250ms 一次。 */
    var onProgress: ((Int, Int) -> Unit)? = null
    var onEnded: (() -> Unit)? = null
    var onError: ((Int, Int) -> Unit)? = null

    private val ticker = object : Runnable {
        override fun run() {
            val p = player
            if (p != null && prepared) {
                val pos = runCatching { p.currentPosition }.getOrDefault(0)
                if (loopStartMs >= 0 && loopEndMs > loopStartMs && pos >= loopEndMs) {
                    runCatching { p.seekTo(loopStartMs) }
                    onProgress?.invoke(loopStartMs, durationMs)
                } else {
                    onProgress?.invoke(pos, durationMs)
                }
            }
            texture.postDelayed(this, 250)
        }
    }

    init {
        setBackgroundColor(android.graphics.Color.TRANSPARENT)
        addView(texture)
        addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyFitMatrix() }
        texture.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                prepareIfReady()
            }

            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                applyFitMatrix()
            }

            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                releasePlayer()
                return true
            }

            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {
                texture.alpha = 1f
            }
        }
    }

    fun prepare(file: File) {
        val path = file.absolutePath
        if (pendingPath == path && player != null) return
        releasePlayer()
        pendingPath = path
        rotationDeg = readRotation(file)
        frameW = 0
        frameH = 0
        probeFrameDirection(file)
        durationMs = 0
        videoW = 0
        videoH = 0
        prepared = false
        wantPlay = true
        prepareIfReady()
    }

    fun setPlaying(play: Boolean) {
        wantPlay = play
        val p = player ?: return
        if (!prepared) return
        runCatching {
            if (play) {
                if (!p.isPlaying) {
                    // 播到结尾后再点播放：MediaPlayer 停在 PlaybackCompleted。
                    // 直接 start()/seekTo(0) 在部分机型会立刻再触发一次完成回调，
                    // 画面卡在 00:00；这里干脆丢掉旧实例，用同一路径重建播放器。
                    val dur = runCatching { p.duration }.getOrDefault(0)
                    if (dur > 0 && p.currentPosition >= dur - 100) {
                        val path = pendingPath
                        if (path != null) {
                            wantPlay = true
                            releasePlayer()
                            pendingPath = path
                            prepareIfReady()
                            return
                        }
                    }
                    p.start()
                }
            } else {
                if (p.isPlaying) p.pause()
            }
        }
    }

    fun seekTo(ms: Int) {
        val p = player ?: return
        if (!prepared) return
        val clamped = ms.coerceIn(0, maxOf(0, durationMs - 50))
        runCatching { p.seekTo(clamped) }
        onProgress?.invoke(clamped, durationMs)
    }

    fun releasePlayer() {
        texture.removeCallbacks(ticker)
        player?.let { p ->
            runCatching { p.setOnCompletionListener(null) }
            runCatching { p.stop() }
            runCatching { p.reset() }
            runCatching { p.release() }
        }
        player = null
        surface?.release()
        surface = null
        prepared = false
        pendingPath = null
    }

    private fun prepareIfReady() {
        val path = pendingPath ?: return
        val st = texture.surfaceTexture ?: return
        if (player != null) return
        val mp = MediaPlayer()
        player = mp
        runCatching {
            // 同一块 SurfaceTexture 上换播放器时，旧 Surface 必须先 release，
            // 否则新播放器拿不到生产者，prepareAsync 会一直不回调。
            val s = Surface(st)
            surface?.release()
            surface = s
            mp.setSurface(s)
            mp.setDataSource(path)
            mp.setVolume(1f, 1f)
            mp.setOnVideoSizeChangedListener { _, w, h ->
                videoW = w
                videoH = h
                applyFitMatrix()
            }
            mp.setOnPreparedListener {
                prepared = true
                durationMs = it.duration
                notifySize()
                if (wantPlay) runCatching { it.start() }
                texture.removeCallbacks(ticker)
                texture.post(ticker)
            }
            mp.setOnCompletionListener {
                if (loopStartMs >= 0 && loopEndMs > loopStartMs) {
                    runCatching { it.seekTo(loopStartMs) }
                    runCatching { it.start() }
                } else {
                    wantPlay = false
                    onEnded?.invoke()
                }
            }
            mp.setOnErrorListener { _, what, extra ->
                releasePlayer()
                onError?.invoke(what, extra)
                true
            }
            mp.prepareAsync()
        }.onFailure {
            releasePlayer()
            onError?.invoke(-1, -1)
        }
    }

    private fun readRotation(file: File): Int = runCatching {
        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(file.absolutePath)
            val raw = mmr.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION
            )?.toIntOrNull() ?: 0
            ((raw % 360) + 360) % 360
        } finally {
            runCatching { mmr.release() }
        }
    }.getOrDefault(0)

    private fun probeFrameDirection(file: File) {
        Thread {
            runCatching {
                val mmr = MediaMetadataRetriever()
                try {
                    mmr.setDataSource(file.absolutePath)
                    val bmp: Bitmap? = mmr.getScaledFrameAtTime(
                        0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 256, 256
                    )
                    if (bmp != null) {
                        frameW = bmp.width
                        frameH = bmp.height
                        runCatching { bmp.recycle() }
                        texture.post { applyFitMatrix() }
                    }
                } finally {
                    runCatching { mmr.release() }
                }
            }
        }.start()
    }

    private fun needSwap(): Boolean {
        if (frameW > 0 && frameH > 0 && videoW > 0 && videoH > 0) {
            return (frameW > frameH) != (videoW > videoH)
        }
        return rotationDeg == 90 || rotationDeg == 270
    }

    private fun notifySize() {
        if (videoW <= 0 || videoH <= 0) return
        val swap = needSwap()
        val shownW = if (swap) videoH else videoW
        val shownH = if (swap) videoW else videoH
        onReady?.invoke(durationMs, shownW, shownH)
    }

    private fun applyFitMatrix() {
        val vw = texture.width
        val vh = texture.height
        if (vw <= 0 || vh <= 0 || videoW <= 0 || videoH <= 0) return
        val swap = needSwap()
        val shownW = if (swap) videoH else videoW
        val shownH = if (swap) videoW else videoH
        val sameAspect = kotlin.math.abs(shownW.toFloat() / shownH - vw.toFloat() / vh) < 0.01f
        val matrix = Matrix()
        if (!sameAspect) {
            val scale = minOf(vw.toFloat() / shownW, vh.toFloat() / shownH)
            val dx = (vw - shownW * scale) / 2f
            val dy = (vh - shownH * scale) / 2f
            matrix.setScale(scale, scale)
            matrix.postTranslate(dx, dy)
        }
        texture.setTransform(matrix)
    }

    override fun onDetachedFromWindow() {
        releasePlayer()
        super.onDetachedFromWindow()
    }
}

/** 视频时间显示：00:00。 */
internal fun videoTimeText(ms: Int): String {
    if (ms <= 0) return "00:00"
    val total = ms / 1000
    return "%02d:%02d".format(total / 60, total % 60)
}
