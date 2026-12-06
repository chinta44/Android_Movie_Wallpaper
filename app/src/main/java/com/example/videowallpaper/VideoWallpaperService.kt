package com.example.videowallpaper

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.RectF
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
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
import kotlin.math.roundToInt

/**
* 端末内・SDカード内の動画をホーム画面の壁紙として再生するWallpaperService。
* バッテリー消費を最小限に抑えるためのライフサイクル管理を徹底しています。
*/
class VideoWallpaperService: WallpaperService() {

    override fun onCreateEngine(): Engine {
        return VideoEngine()
    }

    inner class VideoEngine: Engine() {
        private var exoPlayer: ExoPlayer? = null
        private var activeHolder: SurfaceHolder? = null
        private var currentVideoUri: Uri? = null

        private var isVisible = false
        private var isUserPaused = false
        private var isPowerSaveActive = false

        // バッテリー低下の「状態フラグ」。
        // ACTION_BATTERY_LOW で true になり、ACTION_BATTERY_OKAY が来るまで維持される。
        // このフラグがある間は、画面が再表示されても自動再開しない。
        private var isBatteryLow = false

        private var videoWidth = 0
        private var videoHeight = 0
        private var surfaceWidth = 0
        private var surfaceHeight = 0
        private var isFallbackActive = false

        private val batteryOptimizationManager =
        BatteryOptimizationManager(this@VideoWallpaperService)
        private val mainHandler = Handler(Looper.getMainLooper())

        // 非表示が続いた場合にプレイヤーを解放するタスク（コーデック/メモリの占有を防ぐ）
        private val releasePlayerRunnable = Runnable {
            if (!isVisible) {
                releasePlayer()
            }
        }

        // ダブルタップ検知（画面ダブルタップで動画の一時停止/再開）
        private val gestureDetector = GestureDetector(this@VideoWallpaperService, object: GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                togglePlayPause()
                return true
            }
        })

        // バッテリーセーバー・低残量検知レシーバー
        private val batteryReceiver = object: BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    PowerManager.ACTION_POWER_SAVE_MODE_CHANGED -> {
                        isPowerSaveActive = batteryOptimizationManager.isPowerSaveMode()
                        updatePlaybackState()
                    }
                    Intent.ACTION_BATTERY_LOW -> {
                        // 状態フラグを立て、解消されるまで再表示でも再開しない
                        isBatteryLow = true
                        updatePlaybackState()
                    }
                    Intent.ACTION_BATTERY_OKAY -> {
                        isBatteryLow = false
                        updatePlaybackState()
                    }
                }
            }
        }

        private val playerListener = object: Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                // 未対応コーデック・ファイル消失・権限失効などを無言の黒画面にしない
                val message = "再生エラー（${error.errorCodeName}）: この動画を再生できませんでした"
                WallpaperPreferences.savePlaybackError(this@VideoWallpaperService, message)
                exoPlayer?.stop()
                currentVideoUri?.let { showFallbackThumbnail(it)}
            }

            override fun onRenderedFirstFrame() {
                // 正常に描画できたらエラー表示とフォールバックを解除する
                if (isFallbackActive) {
                    isFallbackActive = false
                }
                WallpaperPreferences.savePlaybackError(this@VideoWallpaperService, null)
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    videoWidth = videoSize.width
                    videoHeight = videoSize.height
                    applyScaling()
                }
            }
        }

        override fun onCreate(surfaceHolder: SurfaceHolder?) {
            super.onCreate(surfaceHolder)
            setTouchEventsEnabled(true)

            // バッテリー状態の監視登録
            val filter = IntentFilter().apply {
                addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
                addAction(Intent.ACTION_BATTERY_LOW)
                addAction(Intent.ACTION_BATTERY_OKAY)
            }
            registerReceiver(batteryReceiver, filter)

            isPowerSaveActive = batteryOptimizationManager.isPowerSaveMode()
            isBatteryLow = detectInitialBatteryLow()
        }

        override fun onSurfaceCreated(holder: SurfaceHolder) {
            super.onSurfaceCreated(holder)
            activeHolder = holder
            initializePlayer(holder)
        }

        override fun onSurfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            super.onSurfaceChanged(holder, format, width, height)
            activeHolder = holder
            surfaceWidth = width
            surfaceHeight = height
            applyScaling()
            if (isFallbackActive) {
                currentVideoUri?.let { showFallbackThumbnail(it)}
            }
        }

        override fun onSurfaceDestroyed(holder: SurfaceHolder) {
            super.onSurfaceDestroyed(holder)
            mainHandler.removeCallbacks(releasePlayerRunnable)
            releasePlayer()
            activeHolder = null
        }

        /**
        * 省電力の要：ホーム画面の可視性変更コールバック
        * 他のアプリを開いた時や画面ロック時は false が渡されます。
        */
        override fun onVisibilityChanged(visible: Boolean) {
            super.onVisibilityChanged(visible)
            this.isVisible = visible

            if (visible) {
                mainHandler.removeCallbacks(releasePlayerRunnable)
                val holder = activeHolder
                if (holder!= null) {
                    val selectedUri = WallpaperPreferences.getSelectedVideoUri(this@VideoWallpaperService)
                    when {
                        exoPlayer == null -> initializePlayer(holder)
                        // 設定画面で別の動画が選ばれていたら読み直す
                        selectedUri!= null && selectedUri!= currentVideoUri -> {
                            releasePlayer()
                            initializePlayer(holder)
                        }
                        // エラーでフォールバック中なら一度だけ再試行する
                        isFallbackActive -> {
                            releasePlayer()
                            initializePlayer(holder)
                        }
                    }
                }
                updatePlaybackState()
            } else {
                // 他のアプリが前面に来た/画面オフ時は即座に停止！
                exoPlayer?.pause()
                // 非表示が一定時間続いたらプレイヤー自体を解放する
                mainHandler.removeCallbacks(releasePlayerRunnable)
                mainHandler.postDelayed(releasePlayerRunnable, HIDDEN_RELEASE_DELAY_MS)
            }
        }

        override fun onTouchEvent(event: MotionEvent) {
            super.onTouchEvent(event)
            gestureDetector.onTouchEvent(event)
        }

        private fun initializePlayer(holder: SurfaceHolder) {
            if (exoPlayer!= null) return

            // SharedPreferences から永続化された動画URIを取得
            val videoUri = WallpaperPreferences.getSelectedVideoUri(this@VideoWallpaperService)
            ?: return
            currentVideoUri = videoUri
            isFallbackActive = false

            // 音声は音量ゼロではなく、音声トラック自体を選ばないことで
            // デコーダやミキサーを一切起動させない
            val trackSelector = DefaultTrackSelector(this@VideoWallpaperService)
            val trackSelectorParams = trackSelector.buildUponParameters()
            trackSelectorParams.setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
            trackSelector.parameters = trackSelectorParams.build()

            exoPlayer = ExoPlayer.Builder(this@VideoWallpaperService)
            .setTrackSelector(trackSelector)
            .build()
            .apply {
                addListener(playerListener)
                setVideoSurfaceHolder(holder)
                repeatMode = Player.REPEAT_MODE_ALL

                val mediaItem = MediaItem.fromUri(videoUri)
                setMediaItem(mediaItem)
                prepare()
            }
            updatePlaybackState()
        }

        private fun releasePlayer() {
            exoPlayer?.let { player ->
                player.removeListener(playerListener)
                player.stop()
                player.release()
            }
            exoPlayer = null
        }

        private fun togglePlayPause() {
            isUserPaused =!isUserPaused
            updatePlaybackState()
        }

        /**
        * 再生可否の判断をここへ一元化する。
        * BatteryOptimizationManager の評価（フレームレート/一時停止要否）を実際に反映する。
        */
        private fun updatePlaybackState() {
            val player = exoPlayer?: return
            val profile = batteryOptimizationManager.evaluateCurrentProfile()
            applyFrameRate(profile.targetFrameRate)

            val shouldPlay = isVisible &&
            !isUserPaused &&
            !isPowerSaveActive &&
            !isBatteryLow &&
            !profile.pausePlayback &&
            !isFallbackActive

            if (shouldPlay) {
                player.play()
            } else {
                player.pause()
            }
        }

        /** 壁紙 Surface へ目標フレームレートを適用する（API 30+） */
        private fun applyFrameRate(targetFrameRate: Float) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
            val surface: Surface = activeHolder?.surface?: return
            try {
                if (surface.isValid) {
                    surface.setFrameRate(
                    targetFrameRate,
                    Surface.FRAME_RATE_COMPATIBILITY_DEFAULT
                )
                }
            } catch (e: Exception) {
                // 端末によっては未対応の場合があるため無視する
            }
        }

        /**
        * アスペクト比のスケーリング。
        * 動画のアスペクト比を保ったまま、crop（全面を覆う）/ fit（全体を収める）に
        * 応じたバッファサイズを Surface に設定する。
        */
        private fun applyScaling() {
            val holder = activeHolder?: return
            if (videoWidth <= 0 || videoHeight <= 0 || surfaceWidth <= 0 || surfaceHeight <= 0) {
                return
            }
            val videoAspect = videoWidth.toFloat() / videoHeight.toFloat()
            val fitMode = WallpaperPreferences.getFitMode(this@VideoWallpaperService)

            val fixedWidth: Int
            val fixedHeight: Int
            if (fitMode == WallpaperPreferences.FIT_MODE_FIT) {
                // 全体を収める：画面内に収まる最大サイズ
                if (videoAspect > surfaceWidth.toFloat() / surfaceHeight.toFloat()) {
                    fixedWidth = surfaceWidth
                    fixedHeight = (surfaceWidth / videoAspect).roundToInt()
                } else {
                    fixedWidth = (surfaceHeight * videoAspect).roundToInt()
                    fixedHeight = surfaceHeight
                }
            } else {
                // 全面を覆う：画面全体を覆う最小サイズ（はみ出しは切り取られる）
                if (videoAspect > surfaceWidth.toFloat() / surfaceHeight.toFloat()) {
                    fixedWidth = (surfaceHeight * videoAspect).roundToInt()
                    fixedHeight = surfaceHeight
                } else {
                    fixedWidth = surfaceWidth
                    fixedHeight = (surfaceWidth / videoAspect).roundToInt()
                }
            }
            try {
                holder.setFixedSize(
                fixedWidth.coerceAtLeast(1),
                fixedHeight.coerceAtLeast(1)
            )
            } catch (e: Exception) {
                // 無視
            }
        }

        /** 再生エラー時に動画のサムネイル静止画へフォールバックする */
        private fun showFallbackThumbnail(videoUri: Uri) {
            isFallbackActive = true
            Thread {
                val bitmap: Bitmap? = try {
                    val retriever = MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(this@VideoWallpaperService, videoUri)
                        retriever.getFrameAtTime(
                        0,
                        MediaMetadataRetriever.OPTION_CLOSEST_SYNC
                    )
                    } finally {
                        retriever.release()
                    }
                } catch (e: Exception) {
                    null
                }
                mainHandler.post { drawFallbackFrame(bitmap)}
            }.start()
        }

        private fun drawFallbackFrame(bitmap: Bitmap?) {
            val holder = activeHolder?: return
            try {
                val canvas = holder.lockCanvas()?: return
                try {
                    canvas.drawColor(Color.BLACK)
                    if (bitmap!= null) {
                        val dest = computeBitmapDestRect(bitmap, canvas.width, canvas.height)
                        canvas.drawBitmap(bitmap, null, dest, null)
                    }
                } finally {
                    holder.unlockCanvasAndPost(canvas)
                }
            } catch (e: Exception) {
                // Surface が既に破棄されている場合などは無視する
            }
        }

        private fun computeBitmapDestRect(bitmap: Bitmap, canvasWidth: Int, canvasHeight: Int): RectF {
            if (canvasWidth <= 0 || canvasHeight <= 0 || bitmap.width <= 0 || bitmap.height <= 0) {
                return RectF(0f, 0f, canvasWidth.toFloat(), canvasHeight.toFloat())
            }
            val bitmapAspect = bitmap.width.toFloat() / bitmap.height.toFloat()
            val canvasAspect = canvasWidth.toFloat() / canvasHeight.toFloat()
            val fitMode = WallpaperPreferences.getFitMode(this@VideoWallpaperService)
            val scale = if (fitMode == WallpaperPreferences.FIT_MODE_FIT) {
                if (bitmapAspect > canvasAspect) {
                    canvasWidth.toFloat() / bitmap.width
                } else {
                    canvasHeight.toFloat() / bitmap.height
                }
            } else {
                if (bitmapAspect > canvasAspect) {
                    canvasHeight.toFloat() / bitmap.height
                } else {
                    canvasWidth.toFloat() / bitmap.width
                }
            }
            val drawWidth = bitmap.width * scale
            val drawHeight = bitmap.height * scale
            val left = (canvasWidth - drawWidth) / 2f
            val top = (canvasHeight - drawHeight) / 2f
            return RectF(left, top, left + drawWidth, top + drawHeight)
        }

        /** 起動直後のバッテリー低下状態をスティッキーインテントから判定する */
        private fun detectInitialBatteryLow(): Boolean {
            val sticky = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if (sticky!= null) {
                val level = sticky.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = sticky.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
                if (level >= 0 && scale > 0) {
                    val pct = level * 100 / scale
                    return pct <= BatteryOptimizationManager.LOW_BATTERY_THRESHOLD_PCT
                }
            }
            return batteryOptimizationManager.currentBatteryPct()
            in 0..BatteryOptimizationManager.LOW_BATTERY_THRESHOLD_PCT
        }

        override fun onDestroy() {
            super.onDestroy()
            mainHandler.removeCallbacks(releasePlayerRunnable)
            try {
                unregisterReceiver(batteryReceiver)
            } catch (e: Exception) {
                // 無視
            }
            releasePlayer()
        }

        companion object {
            /** 非表示がこの時間続いたらプレイヤーを解放する（5分） */
            private const val HIDDEN_RELEASE_DELAY_MS = 5 * 60 * 1000L
        }
    }
}
