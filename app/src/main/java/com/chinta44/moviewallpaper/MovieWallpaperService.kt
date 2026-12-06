package com.chinta44.moviewallpaper

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.wallpaper.WallpaperService
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import java.time.LocalDate
import java.util.concurrent.Executors

/** 非表示がこの時間続いたらプレイヤーを解放する（5分） */
private const val HIDDEN_RELEASE_DELAY_MS = 5 * 60 * 1000L

/** 音声トラックを無効化した ExoPlayer を作る（壁紙・プレビュー共通） */
internal fun createSilentPlayer(context: Context): ExoPlayer {
    val trackSelector = DefaultTrackSelector(context).apply {
        setParameters(
            buildUponParameters().setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
        )
    }
    return ExoPlayer.Builder(context)
        .setTrackSelector(trackSelector)
        .build()
}

class MovieWallpaperService : WallpaperService() {

    override fun onCreateEngine(): Engine = MovieEngine()

    inner class MovieEngine : Engine() {

        private val appContext: Context get() = this@MovieWallpaperService.applicationContext
        private val powerPolicy = PowerPolicy(this@MovieWallpaperService)
        private val handler = Handler(Looper.getMainLooper())
        private val thumbnailExecutor = Executors.newSingleThreadExecutor()

        private var player: ExoPlayer? = null
        private var isVisibleNow = false
        private var userPaused = false

        /** ACTION_BATTERY_LOW を受けたら true。BATTERY_OKAY が来るまで再表示でも再開しない */
        private var batteryLowLatched = false

        private var videoWidth = 0
        private var videoHeight = 0
        private var loadedUri: Uri? = null
        private var fallbackBitmap: Bitmap? = null

        private val releasePlayerRunnable = Runnable { releasePlayer() }

        private val batteryReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_BATTERY_LOW -> {
                        batteryLowLatched = true
                        applyPlaybackState()
                    }
                    Intent.ACTION_BATTERY_OKAY -> {
                        batteryLowLatched = false
                        applyPlaybackState()
                    }
                }
            }
        }

        private val gestureDetector = GestureDetector(
            this@MovieWallpaperService,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDoubleTap(e: MotionEvent): Boolean {
                    userPaused = !userPaused
                    applyPlaybackState()
                    return true
                }
            }
        )

        private val playerListener = object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                WallpaperPreferences.savePlaybackError(
                    appContext,
                    "再生エラー: ${error.errorCodeName}"
                )
                showFallback()
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) {
                    WallpaperPreferences.savePlaybackError(appContext, null)
                }
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    videoWidth = videoSize.width
                    videoHeight = videoSize.height
                    updateSurfaceSize()
                }
            }
        }

        override fun onCreate(surfaceHolder: SurfaceHolder) {
            super.onCreate(surfaceHolder)
            setTouchEventsEnabled(true)
            batteryLowLatched = detectInitialBatteryLow()
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_BATTERY_LOW)
                addAction(Intent.ACTION_BATTERY_OKAY)
            }
            if (Build.VERSION.SDK_INT >= 33) {
                this@MovieWallpaperService.registerReceiver(
                    batteryReceiver, filter, Context.RECEIVER_NOT_EXPORTED
                )
            } else {
                this@MovieWallpaperService.registerReceiver(batteryReceiver, filter)
            }
        }

        override fun onDestroy() {
            handler.removeCallbacks(releasePlayerRunnable)
            runCatching {
                this@MovieWallpaperService.unregisterReceiver(batteryReceiver)
            }
            releasePlayer()
            thumbnailExecutor.shutdownNow()
            super.onDestroy()
        }

        override fun onSurfaceCreated(holder: SurfaceHolder) {
            super.onSurfaceCreated(holder)
            ensurePlayer()
            loadActiveVideo()
        }

        override fun onSurfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            super.onSurfaceChanged(holder, format, width, height)
            updateSurfaceSize()
        }

        override fun onSurfaceDestroyed(holder: SurfaceHolder) {
            handler.removeCallbacks(releasePlayerRunnable)
            releasePlayer()
            super.onSurfaceDestroyed(holder)
        }

        override fun onVisibilityChanged(visible: Boolean) {
            super.onVisibilityChanged(visible)
            isVisibleNow = visible
            if (visible) {
                handler.removeCallbacks(releasePlayerRunnable)
                ensurePlayer()
                if (maybeRotateDaily()) {
                    loadActiveVideo()
                }
                applyPlaybackState()
            } else {
                player?.pause()
                handler.postDelayed(releasePlayerRunnable, HIDDEN_RELEASE_DELAY_MS)
            }
        }

        override fun onTouchEvent(event: MotionEvent) {
            gestureDetector.onTouchEvent(event)
            super.onTouchEvent(event)
        }

        // ---- プレイヤー管理 ----

        private fun ensurePlayer() {
            if (player != null) return
            val p = createSilentPlayer(appContext)
            p.repeatMode = Player.REPEAT_MODE_ALL
            p.addListener(playerListener)
            p.setVideoSurfaceHolder(surfaceHolder)
            player = p
            if (loadedUri != null) {
                p.setMediaItem(MediaItem.fromUri(loadedUri!!))
                p.prepare()
            }
        }

        private fun releasePlayer() {
            player?.removeListener(playerListener)
            player?.release()
            player = null
        }

        private fun loadActiveVideo() {
            maybeRotateDaily()
            val uri = WallpaperPreferences.getActiveVideoUri(appContext)
            loadedUri = uri
            if (uri == null) {
                WallpaperPreferences.savePlaybackError(appContext, "動画が未選択です")
                showFallback()
                return
            }
            val p = player ?: return
            p.setMediaItem(MediaItem.fromUri(uri))
            p.prepare()
            applyPlaybackState()
        }

        /**
         * 日替わり切替が有効で日付が変わっていたら次の動画へ進める。
         * 実際に切り替えた場合のみ true。
         */
        private fun maybeRotateDaily(): Boolean {
            if (!WallpaperPreferences.isDailyRotationEnabled(appContext)) return false
            val videos = WallpaperPreferences.getVideoUris(appContext)
            if (videos.size <= 1) {
                WallpaperPreferences.setLastShownDate(appContext, LocalDate.now().toString())
                return false
            }
            val today = LocalDate.now().toString()
            val last = WallpaperPreferences.getLastShownDate(appContext)
            if (last == today) return false
            WallpaperPreferences.setLastShownDate(appContext, today)
            if (last == null) return false // 初回は切替せず日付だけ記録
            val next = (WallpaperPreferences.getActiveIndex(appContext) + 1) % videos.size
            WallpaperPreferences.setActiveIndex(appContext, next)
            return true
        }

        // ---- 再生制御 ----

        private fun applyPlaybackState() {
            val p = player ?: return
            val profile = powerPolicy.evaluate()
            applyFrameRate(profile.targetFrameRate)
            val shouldPlay = isVisibleNow && !userPaused && !batteryLowLatched && !profile.shouldPause
            if (shouldPlay) p.play() else p.pause()
        }

        private fun applyFrameRate(frameRate: Float) {
            if (Build.VERSION.SDK_INT < 30) return
            val surface: Surface = surfaceHolder.surface ?: return
            runCatching {
                surface.setFrameRate(frameRate, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT)
            }
        }

        /** 起動時点のバッテリー低下を sticky broadcast から判定する */
        private fun detectInitialBatteryLow(): Boolean {
            val intent = this@MovieWallpaperService.registerReceiver(
                null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            ) ?: return false
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            if (level < 0 || scale <= 0) return false
            return (level * 100 / scale) <= PowerPolicy.LOW_BATTERY_THRESHOLD_PCT
        }

        // ---- 表示サイズ（crop / fit） ----

        private fun updateSurfaceSize() {
            val holder = surfaceHolder ?: return
            val frame = holder.surfaceFrame ?: return
            val frameW = frame.width()
            val frameH = frame.height()
            if (frameW <= 0 || frameH <= 0 || videoWidth <= 0 || videoHeight <= 0) return

            val videoAspect = videoWidth.toFloat() / videoHeight.toFloat()
            val frameAspect = frameW.toFloat() / frameH.toFloat()
            val crop = WallpaperPreferences.getFitMode(appContext) ==
                WallpaperPreferences.FIT_MODE_CROP

            val (w, h) = if (crop) {
                // 画面全体を覆う：不足しないよう片方を広げる
                if (videoAspect > frameAspect) {
                    (frameH * videoAspect).toInt() to frameH
                } else {
                    frameW to (frameW / videoAspect).toInt()
                }
            } else {
                // 動画全体を収める：はみ出さないよう片方を狭める
                if (videoAspect > frameAspect) {
                    frameW to (frameW / videoAspect).toInt()
                } else {
                    (frameH * videoAspect).toInt() to frameH
                }
            }
            if (w > 0 && h > 0) holder.setFixedSize(w, h)
        }

        // ---- 静止画フォールバック ----

        private fun showFallback() {
            val uri = loadedUri
            if (uri == null) {
                drawFallbackBitmap(null)
                return
            }
            if (fallbackBitmap != null) {
                drawFallbackBitmap(fallbackBitmap)
                return
            }
            thumbnailExecutor.execute {
                val bmp = runCatching {
                    val retriever = MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(appContext, uri)
                        retriever.frameAtTime
                    } finally {
                        retriever.release()
                    }
                }.getOrNull()
                handler.post {
                    fallbackBitmap = bmp
                    drawFallbackBitmap(bmp)
                }
            }
        }

        private fun drawFallbackBitmap(bitmap: Bitmap?) {
            val holder = surfaceHolder ?: return
            var canvas: Canvas? = null
            try {
                canvas = holder.lockCanvas() ?: return
                canvas.drawColor(Color.BLACK)
                if (bitmap != null) {
                    val frame = holder.surfaceFrame
                    val destW = if (frame != null && frame.width() > 0) frame.width() else canvas.width
                    val destH = if (frame != null && frame.height() > 0) frame.height() else canvas.height
                    val scale = maxOf(
                        destW.toFloat() / bitmap.width,
                        destH.toFloat() / bitmap.height
                    )
                    val scaledW = bitmap.width * scale
                    val scaledH = bitmap.height * scale
                    val paint = Paint(Paint.FILTER_BITMAP_FLAG)
                    canvas.save()
                    canvas.translate((destW - scaledW) / 2f, (destH - scaledH) / 2f)
                    canvas.scale(scale, scale)
                    canvas.drawBitmap(bitmap, 0f, 0f, paint)
                    canvas.restore()
                }
            } catch (_: Exception) {
                // Surface が既に破棄されている場合は何もしない
            } finally {
                if (canvas != null) {
                    runCatching { holder.unlockCanvasAndPost(canvas) }
                }
            }
        }
    }
}
