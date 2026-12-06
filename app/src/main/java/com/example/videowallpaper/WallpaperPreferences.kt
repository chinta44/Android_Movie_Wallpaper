package com.example.videowallpaper

import android.content.Context
import android.net.Uri

object WallpaperPreferences {
    private const val PREF_NAME = "wallpaper_prefs"
    private const val KEY_VIDEO_URI = "selected_video_uri"
    private const val KEY_FIT_MODE = "fit_mode"
    private const val KEY_PLAYBACK_ERROR = "playback_error"

    /** 動画のアスペクト比を保ったまま画面全体を覆う（はみ出し部分は切り取られる） */
    const val FIT_MODE_CROP = "crop"

    /** 動画全体が画面内に収まるように表示する（余白が出る場合がある） */
    const val FIT_MODE_FIT = "fit"

    fun saveSelectedVideoUri(context: Context, uri: Uri) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_VIDEO_URI, uri.toString())
            .apply()
    }

    fun getSelectedVideoUri(context: Context): Uri? {
        val uriStr = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_VIDEO_URI, null) ?: return null
        return Uri.parse(uriStr)
    }

    fun saveFitMode(context: Context, fitMode: String) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_FIT_MODE, fitMode)
            .apply()
    }

    fun getFitMode(context: Context): String {
        return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_FIT_MODE, FIT_MODE_CROP) ?: FIT_MODE_CROP
    }

    /** 壁紙エンジン側で発生した再生エラーを、設定画面でも確認できるよう保存する */
    fun savePlaybackError(context: Context, message: String?) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .apply {
                if (message.isNullOrBlank()) {
                    remove(KEY_PLAYBACK_ERROR)
                } else {
                    putString(KEY_PLAYBACK_ERROR, message)
                }
            }
            .apply()
    }

    fun getPlaybackError(context: Context): String? {
        return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_PLAYBACK_ERROR, null)
    }
}
