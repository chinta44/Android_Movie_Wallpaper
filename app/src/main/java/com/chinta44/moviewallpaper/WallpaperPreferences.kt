package com.chinta44.moviewallpaper

import android.content.Context
import android.net.Uri

/**
 * 壁紙アプリの設定保存。
 *
 * - 登録動画は順序が意味を持つ（日替わり切替）ため、改行区切りの文字列で保持する
 * - 動画 URI は Photo Picker 経由（読み取り許可はシステム側で保持）か、
 *   旧 SAF 経由（takePersistableUriPermission で永続化済み）のどちらか。
 *   どちらも URI 文字列の保存だけで壁紙サービス側から読み取れる
 */
object WallpaperPreferences {
    private const val PREF_NAME = "movie_wallpaper_prefs"
    private const val KEY_VIDEO_URIS = "video_uris"
    private const val KEY_ACTIVE_INDEX = "active_index"
    private const val KEY_FIT_MODE = "fit_mode"
    private const val KEY_DAILY_ROTATION = "daily_rotation"
    private const val KEY_LAST_SHOWN_DATE = "last_shown_date"
    private const val KEY_PLAYBACK_ERROR = "playback_error"

    /** 動画のアスペクト比を保ったまま画面全体を覆う（はみ出し部分は切り取られる） */
    const val FIT_MODE_CROP = "crop"

    /** 動画全体が画面内に収まるように表示する（余白が出る場合がある） */
    const val FIT_MODE_FIT = "fit"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    // ---- 登録動画リスト ----

    fun getVideoUris(context: Context): List<Uri> {
        val raw = prefs(context).getString(KEY_VIDEO_URIS, null) ?: return emptyList()
        if (raw.isBlank()) return emptyList()
        return raw.split("\n").filter { it.isNotBlank() }.map { Uri.parse(it) }
    }

    fun setVideoUris(context: Context, uris: List<Uri>) {
        val active = getActiveIndex(context).coerceIn(0, maxOf(0, uris.size - 1))
        prefs(context).edit()
            .putString(KEY_VIDEO_URIS, uris.joinToString("\n") { it.toString() })
            .putInt(KEY_ACTIVE_INDEX, active)
            .apply()
    }

    /** 動画を追加する。既に登録済みならその位置を返す。戻り値は登録インデックス */
    fun addVideo(context: Context, uri: Uri): Int {
        val list = getVideoUris(context).toMutableList()
        val existing = list.indexOf(uri)
        if (existing >= 0) return existing
        list.add(uri)
        setVideoUris(context, list)
        return list.size - 1
    }

    fun removeVideo(context: Context, uri: Uri) {
        val list = getVideoUris(context).toMutableList()
        if (!list.remove(uri)) return
        setVideoUris(context, list)
    }

    // ---- 表示中の動画 ----

    fun getActiveIndex(context: Context): Int {
        val size = getVideoUris(context).size
        if (size == 0) return 0
        return prefs(context).getInt(KEY_ACTIVE_INDEX, 0).coerceIn(0, size - 1)
    }

    fun setActiveIndex(context: Context, index: Int) {
        prefs(context).edit().putInt(KEY_ACTIVE_INDEX, index).apply()
    }

    fun getActiveVideoUri(context: Context): Uri? {
        val list = getVideoUris(context)
        if (list.isEmpty()) return null
        return list[getActiveIndex(context)]
    }

    // ---- フィット方法 ----

    fun getFitMode(context: Context): String =
        prefs(context).getString(KEY_FIT_MODE, FIT_MODE_CROP) ?: FIT_MODE_CROP

    fun setFitMode(context: Context, fitMode: String) {
        prefs(context).edit().putString(KEY_FIT_MODE, fitMode).apply()
    }

    // ---- 日替わり自動切替 ----

    fun isDailyRotationEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_DAILY_ROTATION, false)

    fun setDailyRotationEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_DAILY_ROTATION, enabled).apply()
    }

    /** 最後に動画を表示（または切替判定）した日付。ISO 形式 yyyy-MM-dd */
    fun getLastShownDate(context: Context): String? =
        prefs(context).getString(KEY_LAST_SHOWN_DATE, null)

    fun setLastShownDate(context: Context, date: String) {
        prefs(context).edit().putString(KEY_LAST_SHOWN_DATE, date).apply()
    }

    // ---- 再生エラー（設定画面への状態表示用） ----

    fun savePlaybackError(context: Context, message: String?) {
        prefs(context).edit().apply {
            if (message.isNullOrBlank()) remove(KEY_PLAYBACK_ERROR)
            else putString(KEY_PLAYBACK_ERROR, message)
        }.apply()
    }

    fun getPlaybackError(context: Context): String? =
        prefs(context).getString(KEY_PLAYBACK_ERROR, null)
}
