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
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import java.time.LocalDate
import java.util.concurrent.Executors

/** 非表示がこの時間続いたらプレイヤーを解放する（5分） */
private const val HIDDEN_RELEASE_DELAY_MS = 5 * 60 * 1000L

/** 再生エラー時の自動リトライ間隔（バックオフ）。この回数を使い切ったら自動リトライは止め、
 *  次回表示時（onVisibilityChanged）にプレイヤー再生成で復旧を試みる */
private val ERROR_RETRY_DELAYS_MS = longArrayOf(3_000L, 10_000L, 30_000L, 60_000L, 60_000L, 60_000L)

/** バックオフを使い切った後も諦めず、この間隔で再試行し続ける（5分）。
 *  以前は6回で打ち切っていたため、一時的なデコーダー初期化失敗でも
 *  壁紙を設定し直すまで静止画のまま固定されてしまった */
private const val ERROR_RETRY_MAX_DELAY_MS = 5 * 60 * 1000L

/** リトライがこの回数に達したら、再 prepare ではなくプレイヤー自体を作り直す */
private const val RECREATE_PLAYER_AFTER_RETRIES = 3

/** ウォッチドッグの確認間隔（表示中のみ） */
private const val WATCHDOG_INTERVAL_MS = 10_000L

/** ウォッチドッグで停滞をこの回数連続検知したら再初期化する（10秒×3＝約30秒停滞） */
private const val WATCHDOG_STALL_LIMIT = 3

/** 音声トラックを無効化した ExoPlayer を作る（壁紙・プレビュー共通） */
internal fun createSilentPlayer(
    context: Context,
    preferSoftwareDecoder: Boolean = false
): ExoPlayer {
    val trackSelector = DefaultTrackSelector(context).apply {
        setParameters(
            buildUponParameters().setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
        )
    }
    val renderersFactory = DefaultRenderersFactory(context)
        // ハードウェアデコーダーが掴めない／初期化に失敗したら
        // 別のデコーダー（ソフトウェア含む）へフォールバックさせる
        .setEnableDecoderFallback(true)
    if (preferSoftwareDecoder) {
        // 再試行を繰り返しても初期化できない場合はソフトウェアデコーダーを優先する。
        // 端末のハードウェアデコーダーのインスタンス上限や固着を回避するため
        renderersFactory.setMediaCodecSelector(MediaCodecSelector { mimeType, secure, tunneling ->
            MediaCodecUtil.getDecoderInfos(mimeType, secure, tunneling)
                .sortedByDescending { info ->
                    info.name.startsWith("c2.android.") ||
                        info.name.startsWith("OMX.google.")
                }
        })
    }
    return ExoPlayer.Builder(context, renderersFactory)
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

        /** 再生エラー状態。READY 復帰・プレイヤー再生成・動画切替で解除する */
        private var inErrorState = false

        /** エラー自動リトライの試行回数 */
        private var retryAttempt = 0

        /** 再試行が続いたらソフトウェアデコーダー優先で作り直す */
        private var preferSoftwareDecoder = false

        /** ウォッチドッグ用：前回確認時の再生位置と停滞連続回数 */
        private var lastWatchdogPositionMs = -1L
        private var watchdogStallCount = 0

        private var videoWidth = 0
        private var videoHeight = 0
        private var loadedUri: Uri? = null
        private var fallbackBitmap: Bitmap? = null

        /** setFixedSize を最後に適用したサイズ。同じ値での再適用（サーフェス再生成の誘発）を避ける */
        private var lastFixedWidth = -1
        private var lastFixedHeight = -1

        private val releasePlayerRunnable = Runnable { runCatching { releasePlayer() } }

        private val errorRetryRunnable = Runnable {
            guard("errorRetry") { performErrorRetry() }
        }

        private val watchdogRunnable: Runnable = object : Runnable {
            override fun run() {
                guard("watchdog") { checkWatchdog() }
                if (isVisibleNow) {
                    handler.postDelayed(this, WATCHDOG_INTERVAL_MS)
                }
            }
        }

        private val powerReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                guard("powerReceiver") {
                    when (intent?.action) {
                        Intent.ACTION_BATTERY_LOW -> {
                            batteryLowLatched = true
                            applyPlaybackState()
                        }
                        Intent.ACTION_BATTERY_OKAY -> {
                            batteryLowLatched = false
                            applyPlaybackState()
                        }
                        Intent.ACTION_POWER_CONNECTED -> {
                            // 充電開始で残量が閾値を超えていればラッチを解く。
                            // 閾値以下の間は PowerPolicy 側でも停止判定になる
                            if (powerPolicy.currentBatteryPct() >
                                PowerPolicy.LOW_BATTERY_THRESHOLD_PCT
                            ) {
                                batteryLowLatched = false
                            }
                            applyPlaybackState()
                        }
                        // 省電力モードの切替・充電終了でも再生状態を再評価する
                        // （省電力解除後に画面切替まで再開しない、を防ぐ）
                        PowerManager.ACTION_POWER_SAVE_MODE_CHANGED,
                        Intent.ACTION_POWER_DISCONNECTED -> applyPlaybackState()
                    }
                }
            }
        }

        private val gestureDetector = GestureDetector(
            this@MovieWallpaperService,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onDoubleTap(e: MotionEvent): Boolean {
                    userPaused = !userPaused
                    // 誤爆停止に気づけるよう、設定画面の状態欄にも出す
                    // （エラー表示中は上書きしない）
                    if (!inErrorState) {
                        runCatching {
                            WallpaperPreferences.savePlaybackError(
                                appContext,
                                if (userPaused) {
                                    "ダブルタップで一時停止中（もう一度ダブルタップで再開）"
                                } else {
                                    null
                                }
                            )
                        }
                    }
                    applyPlaybackState()
                    return true
                }
            }
        )

        private val playerListener = object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                inErrorState = true
                runCatching {
                    WallpaperPreferences.savePlaybackError(
                        appContext,
                        "再生エラー: ${error.errorCodeName}（自動復旧を試みています）"
                    )
                }
                runCatching { showFallback() }
                // エラー1回で静止画のまま固定されないよう、バックオフ付きで再試行する
                scheduleErrorRetry()
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) {
                    inErrorState = false
                    retryAttempt = 0
                    preferSoftwareDecoder = false
                    handler.removeCallbacks(errorRetryRunnable)
                    if (!userPaused) {
                        runCatching { WallpaperPreferences.savePlaybackError(appContext, null) }
                    }
                }
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    videoWidth = videoSize.width
                    videoHeight = videoSize.height
                    guard("onVideoSizeChanged") { updateSurfaceSize() }
                }
            }
        }

        override fun onCreate(surfaceHolder: SurfaceHolder) {
            super.onCreate(surfaceHolder)
            guard("onCreate") {
                setTouchEventsEnabled(true)
                // エンジン再生成時はダブルタップ停止を引き継がない
                // （誤爆で止めたまま壁紙再設定しても直らない、を防ぐ）
                userPaused = false
                batteryLowLatched = detectInitialBatteryLow()
                val filter = IntentFilter().apply {
                    addAction(Intent.ACTION_BATTERY_LOW)
                    addAction(Intent.ACTION_BATTERY_OKAY)
                    addAction(Intent.ACTION_POWER_CONNECTED)
                    addAction(Intent.ACTION_POWER_DISCONNECTED)
                    addAction(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED)
                }
                if (Build.VERSION.SDK_INT >= 33) {
                    this@MovieWallpaperService.registerReceiver(
                        powerReceiver, filter, Context.RECEIVER_NOT_EXPORTED
                    )
                } else {
                    this@MovieWallpaperService.registerReceiver(powerReceiver, filter)
                }
            }
        }

        override fun onDestroy() {
            handler.removeCallbacks(releasePlayerRunnable)
            handler.removeCallbacks(errorRetryRunnable)
            handler.removeCallbacks(watchdogRunnable)
            runCatching {
                this@MovieWallpaperService.unregisterReceiver(powerReceiver)
            }
            runCatching { releasePlayer() }
            runCatching { thumbnailExecutor.shutdownNow() }
            super.onDestroy()
        }

        override fun onSurfaceCreated(holder: SurfaceHolder) {
            super.onSurfaceCreated(holder)
            guard("onSurfaceCreated") {
                ensurePlayer()
                loadActiveVideo()
            }
        }

        override fun onSurfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            super.onSurfaceChanged(holder, format, width, height)
            guard("onSurfaceChanged") { updateSurfaceSize() }
        }

        override fun onSurfaceDestroyed(holder: SurfaceHolder) {
            handler.removeCallbacks(releasePlayerRunnable)
            handler.removeCallbacks(errorRetryRunnable)
            handler.removeCallbacks(watchdogRunnable)
            lastFixedWidth = -1
            lastFixedHeight = -1
            runCatching { releasePlayer() }
            super.onSurfaceDestroyed(holder)
        }

        override fun onVisibilityChanged(visible: Boolean) {
            super.onVisibilityChanged(visible)
            isVisibleNow = visible
            if (visible) {
                handler.removeCallbacks(releasePlayerRunnable)
                guard("onVisibilityChanged") {
                    ensurePlayer()
                    if (maybeRotateDaily()) {
                        loadActiveVideo()
                    } else {
                        // エラー状態のまま戻ってきたら、壁紙再設定なしで復旧を試みる
                        recoverIfError()
                    }
                    applyPlaybackState()
                    startWatchdog()
                }
            } else {
                runCatching { player?.pause() }
                handler.removeCallbacks(watchdogRunnable)
                lastWatchdogPositionMs = -1L
                watchdogStallCount = 0
                handler.postDelayed(releasePlayerRunnable, HIDDEN_RELEASE_DELAY_MS)
            }
        }

        override fun onTouchEvent(event: MotionEvent) {
            runCatching { gestureDetector.onTouchEvent(event) }
            super.onTouchEvent(event)
        }

        // ---- 安全網 ----

        /**
         * Engine の処理で例外が出てもプロセスごと落とさず、静止画フォールバックに留める。
         * 例外内容は設定画面の「壁紙の状態」に表示されるよう prefs へ記録する
         * （端末固有の不具合を次回報告で特定できるようにするため）。
         */
        private fun guard(where: String, block: () -> Unit) {
            try {
                block()
            } catch (t: Throwable) {
                runCatching {
                    WallpaperPreferences.savePlaybackError(
                        appContext,
                        "壁紙エンジン例外（$where）: ${t.javaClass.simpleName}: " +
                            (t.message ?: "詳細なし")
                    )
                }
                runCatching { showFallback() }
            }
        }

        // ---- プレイヤー管理 ----

        private fun ensurePlayer() {
            if (player != null) return
            // プレイヤーを作り直した時点でエラー状態はリセットする。
            // retryAttempt はここでは戻さない（戻すと再生成のたびに上限が効かなくなる）。
            // リセットは READY 復帰・動画切替・表示復帰時の復旧で行う
            inErrorState = false
            val p = createSilentPlayer(appContext, preferSoftwareDecoder)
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
            val p = player ?: return
            player = null
            runCatching { p.removeListener(playerListener) }
            runCatching { p.release() }
        }

        private fun loadActiveVideo() {
            maybeRotateDaily()
            val uri = WallpaperPreferences.getActiveVideoUri(appContext)
            if (uri != loadedUri) {
                // 動画が切り替わったら、前の動画のフォールバック画像は使わない
                fallbackBitmap = null
            }
            loadedUri = uri
            // 動画を読み直すので、前の動画のエラー・リトライ状態は引き継がない
            inErrorState = false
            retryAttempt = 0
            preferSoftwareDecoder = false
            handler.removeCallbacks(errorRetryRunnable)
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

        /** 今この瞬間、再生しているべきか（表示中・手動停止でない・省電力停止でない） */
        private fun shouldPlayNow(): Boolean =
            isVisibleNow && !userPaused && !batteryLowLatched &&
                !powerPolicy.evaluate().shouldPause

        private fun applyPlaybackState() {
            val p = player ?: return
            val profile = powerPolicy.evaluate()
            applyFrameRate(profile.targetFrameRate)
            val shouldPlay = isVisibleNow && !userPaused && !batteryLowLatched && !profile.shouldPause
            if (shouldPlay) p.play() else p.pause()
        }

        // ---- 自動復旧（エラー再試行 / ウォッチドッグ） ----

        /** エラー後の再試行をバックオフ付きで予約する。上限を超えたら予約しない
         *  （次回表示時の recoverIfError でプレイヤー再生成から再開する） */
        private fun scheduleErrorRetry() {
            if (loadedUri == null) return
            // 上限で打ち切らない。間隔を伸ばしながら再試行し続けることで、
            // デコーダーが解放された時点で自然に復旧する
            val delay = if (retryAttempt < ERROR_RETRY_DELAYS_MS.size) {
                ERROR_RETRY_DELAYS_MS[retryAttempt]
            } else {
                ERROR_RETRY_MAX_DELAY_MS
            }
            retryAttempt++
            handler.removeCallbacks(errorRetryRunnable)
            handler.postDelayed(errorRetryRunnable, delay)
        }

        private fun performErrorRetry() {
            val uri = loadedUri ?: return
            if (!inErrorState) return
            if (!isVisibleNow) {
                // 非表示中はデコーダーを掴みにいかない（プレビュー等と競合するため）。
                // 表示復帰時の recoverIfError でも復旧を試みる
                handler.postDelayed(errorRetryRunnable, 60_000L)
                return
            }
            if (retryAttempt >= RECREATE_PLAYER_AFTER_RETRIES) {
                preferSoftwareDecoder = true
                // 再 prepare で直らないエラーはプレイヤー自体を作り直す
                recreatePlayer()
            } else {
                val p = player ?: run { ensurePlayer(); applyPlaybackState(); return }
                p.setVideoSurfaceHolder(surfaceHolder)
                p.setMediaItem(MediaItem.fromUri(uri))
                p.prepare()
            }
            applyPlaybackState()
        }

        /** 表示復帰時にエラー状態なら、プレイヤー再生成で即座に復旧を試みる */
        private fun recoverIfError() {
            if (!inErrorState && player?.playerError == null) return
            handler.removeCallbacks(errorRetryRunnable)
            retryAttempt = 0
            recreatePlayer()
        }

        private fun recreatePlayer() {
            releasePlayer()
            ensurePlayer() // loadedUri があれば再読込・prepare まで行う
            lastWatchdogPositionMs = -1L
            watchdogStallCount = 0
        }

        private fun startWatchdog() {
            handler.removeCallbacks(watchdogRunnable)
            lastWatchdogPositionMs = -1L
            watchdogStallCount = 0
            handler.postDelayed(watchdogRunnable, WATCHDOG_INTERVAL_MS)
        }

        /**
         * 再生しているはずなのに進んでいない状態（無言停止）を検知して再初期化する。
         * 手動停止・省電力停止・非表示・エラー再試行中は対象外（誤検知防止）。
         */
        private fun checkWatchdog() {
            val p = player ?: return
            if (!shouldPlayNow() || inErrorState) {
                lastWatchdogPositionMs = -1L
                watchdogStallCount = 0
                return
            }
            val stalled = when {
                p.isPlaying -> {
                    val pos = p.currentPosition
                    val dur = p.duration
                    // ループで先頭に戻った場合（pos が減る）は進行とみなす。
                    // 終端付近で止まっている場合も停滞として数える
                    val progressed = lastWatchdogPositionMs < 0 ||
                        pos != lastWatchdogPositionMs
                    lastWatchdogPositionMs = pos
                    !progressed && (dur <= 0 || pos < dur - 500)
                }
                // READY なのに再生していない／バッファリングが長引いている
                p.playbackState == Player.STATE_READY ||
                    p.playbackState == Player.STATE_BUFFERING -> true
                else -> false
            }
            if (!stalled) {
                watchdogStallCount = 0
                return
            }
            watchdogStallCount++
            if (watchdogStallCount >= WATCHDOG_STALL_LIMIT) {
                watchdogStallCount = 0
                lastWatchdogPositionMs = -1L
                runCatching {
                    WallpaperPreferences.savePlaybackError(
                        appContext,
                        "再生停滞を検知し、自動復旧しました"
                    )
                }
                recreatePlayer()
                applyPlaybackState()
            }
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
            // 同じサイズでの setFixedSize はサーフェスの再生成を誘発し、
            // 再生中プレイヤーとの競合の元になるため、値が変わったときだけ適用する
            if (w > 0 && h > 0 && (w != lastFixedWidth || h != lastFixedHeight)) {
                lastFixedWidth = w
                lastFixedHeight = h
                holder.setFixedSize(w, h)
            }
        }

        // ---- 静止画フォールバック ----

        private fun showFallback() {
            // 重要: ExoPlayer（MediaCodec）が使っている Surface に lockCanvas で
            // 静止画を描くと、Surface がCPU描画用に切り替わり、その後の
            // デコーダー初期化が ERROR_CODE_DECODER_INIT_FAILED で失敗し続ける
            // ことがある（プレイヤーを作り直しても同じ Surface を使うため直らず、
            // 壁紙の再設定でしか復旧しなかった）。動画再生中／エラー再試行中は
            // 静止画を描かず、最後のフレームのまま自動復旧を待つ。
            if (loadedUri != null && player != null) return
            val uri = loadedUri
            if (uri == null) {
                drawFallbackBitmap(null)
                return
            }
            if (fallbackBitmap != null) {
                drawFallbackBitmap(fallbackBitmap)
                return
            }
            // Engine 破棄後（executor shutdown 済み）に呼ばれても例外にしない
            val submitted = runCatching {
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
            }.isSuccess
            if (!submitted) {
                drawFallbackBitmap(null)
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
