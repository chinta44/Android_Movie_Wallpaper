package com.example.videowallpaper

import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView

class SettingsActivity : AppCompatActivity() {

    private lateinit var tvSelectedVideoStatus: TextView
    private lateinit var tvSelectedVideoSub: TextView
    private lateinit var tvPlaybackError: TextView
    private lateinit var previewCard: LinearLayout
    private lateinit var playerView: PlayerView
    private lateinit var btnFitCrop: Button
    private lateinit var btnFitFit: Button

    private var previewPlayer: ExoPlayer? = null
    private var currentVideoUri: Uri? = null

    private val selectVideoLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            StoragePickerHelper.persistUriPermission(this, uri)
            // 新しい動画を選んだら、以前の再生エラー表示はクリアする
            WallpaperPreferences.savePlaybackError(this, null)
            currentVideoUri = uri
            updateVideoStatusDisplay(getFileNameFromUri(uri))
            setupPreview(uri)
            refreshPlaybackErrorDisplay()
            Toast.makeText(this, "💖 動画を選択しました！「壁紙に設定する」を押してね", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val scrollView = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#FFF8F9"))
            isFillViewport = true
        }

        val rootLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(36), dp(20), dp(40))
            gravity = Gravity.CENTER_HORIZONTAL
        }

        // 1. かわいいアプリアイコン
        val ivIcon = ImageView(this).apply {
            setImageDrawable(ContextCompat.getDrawable(this@SettingsActivity, R.drawable.ic_launcher))
            val size = dp(76)
            layoutParams = LinearLayout.LayoutParams(size, size).apply {
                bottomMargin = dp(12)
            }
        }
        rootLayout.addView(ivIcon)

        // 2. バージョンバッジ (v1.3.0)
        val tvVersion = TextView(this).apply {
            text = "🎀 Version 1.3.0 (Cute Edition)"
            textSize = 12f
            setTextColor(Color.parseColor("#FF4D6D"))
            typeface = Typeface.DEFAULT_BOLD
            background = ContextCompat.getDrawable(this@SettingsActivity, R.drawable.bg_badge_version)
            setPadding(dp(14), dp(5), dp(14), dp(5))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(10)
            }
        }
        rootLayout.addView(tvVersion)

        // 3. タイトル & サブタイトル
        val tvTitle = TextView(this).apply {
            text = "🌸 動く動画壁紙"
            textSize = 23f
            setTextColor(Color.parseColor("#2E2827"))
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(4)
            }
        }
        rootLayout.addView(tvTitle)

        val tvSubtitle = TextView(this).apply {
            text = "お気に入りの推し動画やペットをホーム画面に ✨"
            textSize = 13f
            setTextColor(Color.parseColor("#857270"))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(24)
            }
        }
        rootLayout.addView(tvSubtitle)

        // 4. 選択中動画ステータスカード
        val statusCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = ContextCompat.getDrawable(this@SettingsActivity, R.drawable.bg_cute_card)
            setPadding(dp(18), dp(18), dp(18), dp(18))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(20)
            }
        }

        val tvCardLabel = TextView(this).apply {
            text = "🎬 選択中の動画ファイル"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#FF4D6D"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(6)
            }
        }
        statusCard.addView(tvCardLabel)

        tvSelectedVideoStatus = TextView(this).apply {
            text = "📂 まだ動画が選ばれていません"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#2E2827"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(4)
            }
        }
        statusCard.addView(tvSelectedVideoStatus)

        tvSelectedVideoSub = TextView(this).apply {
            text = "下の「好きな動画を選ぶ」から設定したい動画を選んでね 💕"
            textSize = 12f
            setTextColor(Color.parseColor("#9E8B89"))
        }
        statusCard.addView(tvSelectedVideoSub)

        // 壁紙エンジンで再生エラーが起きていた場合に表示する注意書き
        tvPlaybackError = TextView(this).apply {
            text = ""
            textSize = 12f
            setTextColor(Color.parseColor("#C9184A"))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(8)
            }
        }
        statusCard.addView(tvPlaybackError)

        rootLayout.addView(statusCard)

        // 5. 動画プレビューカード
        previewCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = ContextCompat.getDrawable(this@SettingsActivity, R.drawable.bg_cute_card)
            setPadding(dp(18), dp(18), dp(18), dp(18))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(20)
            }
            visibility = View.GONE
        }

        val tvPreviewLabel = TextView(this).apply {
            text = "👀 動画プレビュー"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#FF4D6D"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(8)
            }
        }
        previewCard.addView(tvPreviewLabel)

        playerView = PlayerView(this).apply {
            useController = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(220)
            )
        }
        previewCard.addView(playerView)

        rootLayout.addView(previewCard)

        // 6. フィット方法（crop / fit）カード
        val fitCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = ContextCompat.getDrawable(this@SettingsActivity, R.drawable.bg_cute_card)
            setPadding(dp(18), dp(18), dp(18), dp(18))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(20)
            }
        }

        val tvFitLabel = TextView(this).apply {
            text = "🖼️ 動画の表示方法（フィット）"
            textSize = 12f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#FF4D6D"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(4)
            }
        }
        fitCard.addView(tvFitLabel)

        val tvFitDesc = TextView(this).apply {
            text = "「全面に合わせる」は画面いっぱいに広がり端が少し切り取られます。「全体を表示」は動画全体が収まります。"
            textSize = 11f
            setTextColor(Color.parseColor("#9E8B89"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(10)
            }
        }
        fitCard.addView(tvFitDesc)

        val fitRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }

        btnFitCrop = Button(this).apply {
            text = "全面に合わせる"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(
                0,
                dp(46),
                1f
            ).apply {
                marginEnd = dp(6)
            }
            setOnClickListener {
                WallpaperPreferences.saveFitMode(this@SettingsActivity, WallpaperPreferences.FIT_MODE_CROP)
                refreshFitModeButtons()
                applyPreviewResizeMode()
            }
        }
        fitRow.addView(btnFitCrop)

        btnFitFit = Button(this).apply {
            text = "全体を表示"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(
                0,
                dp(46),
                1f
            ).apply {
                marginStart = dp(6)
            }
            setOnClickListener {
                WallpaperPreferences.saveFitMode(this@SettingsActivity, WallpaperPreferences.FIT_MODE_FIT)
                refreshFitModeButtons()
                applyPreviewResizeMode()
            }
        }
        fitRow.addView(btnFitFit)

        fitCard.addView(fitRow)
        rootLayout.addView(fitCard)

        // 7. 動画選択ボタン
        val btnSelect = Button(this).apply {
            text = "💖 好きな動画を選ぶ (推し・ペット)"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            background = ContextCompat.getDrawable(this@SettingsActivity, R.drawable.bg_cute_btn_select)
            elevation = dp(4).toFloat()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(54)
            ).apply {
                bottomMargin = dp(14)
            }
            setOnClickListener {
                selectVideoLauncher.launch(arrayOf("video/*"))
            }
        }
        rootLayout.addView(btnSelect)

        // 8. 壁紙設定ボタン
        val btnSetWallpaper = Button(this).apply {
            text = "🌸 ホーム画面の壁紙に設定する"
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            background = ContextCompat.getDrawable(this@SettingsActivity, R.drawable.bg_cute_btn_apply)
            elevation = dp(4).toFloat()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(54)
            ).apply {
                bottomMargin = dp(24)
            }
            setOnClickListener {
                val intent = Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER).apply {
                    putExtra(
                        WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT,
                        ComponentName(this@SettingsActivity, VideoWallpaperService::class.java)
                    )
                }
                startActivity(intent)
            }
        }
        rootLayout.addView(btnSetWallpaper)

        // 9. 安心ポイントカード
        val safetyCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = ContextCompat.getDrawable(this@SettingsActivity, R.drawable.bg_cute_card)
            setPadding(dp(18), dp(18), dp(18), dp(18))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(24)
            }
        }

        val tvSafetyTitle = TextView(this).apply {
            text = "✨ 安心して使える3つのポイント"
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#2E2827"))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(10)
            }
        }
        safetyCard.addView(tvSafetyTitle)

        safetyCard.addView(createFeatureRow("🔋 電池減らない安心設計", "画面OFFや別アプリを開くと自動で0.0mW完全スリープ！充電を気にせず楽しめます。"))
        safetyCard.addView(createFeatureRow("🔇 電車でも安心の無音設定", "音声は最初から自動でミュート。公共の場所でも音が鳴りません。"))
        safetyCard.addView(createFeatureRow("🖐️ トントン一時停止", "画面をすばやくダブルタップすると、いつでも動画を一時停止できます。"))

        rootLayout.addView(safetyCard)

        // 永続化されたURIがあれば表示更新
        currentVideoUri = WallpaperPreferences.getSelectedVideoUri(this)
        currentVideoUri?.let { uri ->
            updateVideoStatusDisplay(getFileNameFromUri(uri))
            setupPreview(uri)
        }
        refreshFitModeButtons()
        refreshPlaybackErrorDisplay()

        scrollView.addView(rootLayout)
        setContentView(scrollView)
    }

    override fun onResume() {
        super.onResume()
        // 壁紙側で起きた再生エラーの状態を取り直す
        refreshPlaybackErrorDisplay()
        previewPlayer?.play()
    }

    override fun onPause() {
        super.onPause()
        previewPlayer?.pause()
    }

    override fun onDestroy() {
        super.onDestroy()
        previewPlayer?.release()
        previewPlayer = null
    }

    /** 設定画面内のプレビュー再生を準備する（音声トラックは無効化して無音にする） */
    private fun setupPreview(uri: Uri) {
        previewCard.visibility = View.VISIBLE
        if (previewPlayer == null) {
            val trackSelector = DefaultTrackSelector(this)
            val trackSelectorParams = trackSelector.buildUponParameters()
            trackSelectorParams.setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true)
            trackSelector.parameters = trackSelectorParams.build()
            previewPlayer = ExoPlayer.Builder(this)
                .setTrackSelector(trackSelector)
                .build()
            playerView.player = previewPlayer
        }
        applyPreviewResizeMode()
        previewPlayer?.apply {
            setMediaItem(MediaItem.fromUri(uri))
            repeatMode = androidx.media3.common.Player.REPEAT_MODE_ALL
            prepare()
            play()
        }
    }

    private fun applyPreviewResizeMode() {
        playerView.resizeMode = if (WallpaperPreferences.getFitMode(this) == WallpaperPreferences.FIT_MODE_FIT) {
            AspectRatioFrameLayout.RESIZE_MODE_FIT
        } else {
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM
        }
    }

    private fun refreshFitModeButtons() {
        val isCrop = WallpaperPreferences.getFitMode(this) != WallpaperPreferences.FIT_MODE_FIT
        styleFitButton(btnFitCrop, selected = isCrop)
        styleFitButton(btnFitFit, selected = !isCrop)
    }

    private fun styleFitButton(button: Button, selected: Boolean) {
        if (selected) {
            button.background = ContextCompat.getDrawable(this, R.drawable.bg_cute_btn_select)
            button.setTextColor(Color.WHITE)
        } else {
            button.background = ContextCompat.getDrawable(this, R.drawable.bg_cute_card)
            button.setTextColor(Color.parseColor("#786563"))
        }
    }

    private fun refreshPlaybackErrorDisplay() {
        val error = WallpaperPreferences.getPlaybackError(this)
        if (error.isNullOrBlank()) {
            tvPlaybackError.visibility = View.GONE
            tvPlaybackError.text = ""
        } else {
            tvPlaybackError.visibility = View.VISIBLE
            tvPlaybackError.text = "⚠️ 壁紙の再生で問題が起きました：$error\n対応できない形式の動画の可能性があります。別の動画を選び直してみてください。"
        }
    }

    private fun createFeatureRow(title: String, desc: String): View {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(8)
            }

            val tvItemTitle = TextView(this@SettingsActivity).apply {
                text = title
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor("#FF4D6D"))
            }
            addView(tvItemTitle)

            val tvItemDesc = TextView(this@SettingsActivity).apply {
                text = desc
                textSize = 11f
                setTextColor(Color.parseColor("#786563"))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(1)
                }
            }
            addView(tvItemDesc)
        }
    }

    private fun updateVideoStatusDisplay(fileName: String?) {
        if (!fileName.isNullOrEmpty()) {
            tvSelectedVideoStatus.text = "✓ $fileName"
            tvSelectedVideoStatus.setTextColor(Color.parseColor("#2E2827"))
            tvSelectedVideoSub.text = "✨ 壁紙に設定する準備ができました！下のボタンを押してね"
            tvSelectedVideoSub.setTextColor(Color.parseColor("#FF4D6D"))
        }
    }

    private fun getFileNameFromUri(uri: Uri): String {
        var name = uri.lastPathSegment ?: "動画ファイル"
        if (uri.scheme == "content") {
            try {
                contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                    val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIndex != -1 && cursor.moveToFirst()) {
                        name = cursor.getString(nameIndex)
                    }
                }
            } catch (e: Exception) {
                // Ignore
            }
        }
        return name
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }
}
