package com.chinta44.moviewallpaper

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * GitHub Releases（chinta44/Android_Movie_Wallpaper）を使った自動アップデート。
 *
 * - 設定画面を開いたときに最新リリースを確認する
 * - 新しければ APK をアプリ内キャッシュへダウンロードし、
 *   FileProvider 経由のインストール Intent で更新を起動する
 */
object UpdateChecker {

    private const val LATEST_RELEASE_API =
        "https://api.github.com/repos/chinta44/Android_Movie_Wallpaper/releases/latest"
    private const val LATEST_RELEASE_PAGE =
        "https://github.com/chinta44/Android_Movie_Wallpaper/releases/latest"
    private const val RELEASE_DOWNLOAD_BASE =
        "https://github.com/chinta44/Android_Movie_Wallpaper/releases/download"
    // リリース APK のファイル名はワークフローで固定（app-release.apk）
    private const val APK_ASSET_NAME = "app-release.apk"

    data class ReleaseInfo(
        val version: String,
        val apkDownloadUrl: String
    )

    /** インストール済みバージョン（build.gradle.kts が単一の源、PackageManager 経由で読む） */
    fun installedVersionName(context: Context): String {
        return try {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    // GitHub API は User-Agent の無いリクエストを拒否するため、明示的に付ける
    private const val USER_AGENT = "AndroidMovieWallpaper (chinta44/Android_Movie_Wallpaper)"

    /** 最新リリースを取得する。APK アセットが無い・通信失敗などの場合は null */
    suspend fun fetchLatestRelease(): ReleaseInfo? = withContext(Dispatchers.IO) {
        // 主経路は releases/latest のリダイレクト先タグを読む方式。
        // 未認証 GitHub API は IP 単位で 60回/時 の制限があり、モバイル回線の
        // 共有 IP では 403 になって更新に気づけないことがあるため。
        // リダイレクト方式が失敗したら API 方式へフォールバックし、
        // それも失敗したら1回だけ再試行する
        fetchLatestReleaseViaRedirect()
            ?: fetchLatestReleaseOnce()
            ?: fetchLatestReleaseViaRedirect()
    }

    /** releases/latest → releases/tag/vX.Y.Z のリダイレクトから最新タグを読む */
    private fun fetchLatestReleaseViaRedirect(): ReleaseInfo? = runCatching {
        val connection = (URL(LATEST_RELEASE_PAGE).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            instanceFollowRedirects = false
            connectTimeout = 10_000
            readTimeout = 10_000
            setRequestProperty("User-Agent", USER_AGENT)
        }
        try {
            val location = connection.getHeaderField("Location") ?: return@runCatching null
            val tag = location.substringAfterLast("/tag/", "")
                .substringBefore("?").trim()
            if (tag.isBlank()) return@runCatching null
            ReleaseInfo(
                version = tag.removePrefix("v"),
                apkDownloadUrl = "$RELEASE_DOWNLOAD_BASE/$tag/$APK_ASSET_NAME"
            )
        } finally {
            connection.disconnect()
        }
    }.getOrNull()

    private fun fetchLatestReleaseOnce(): ReleaseInfo? =
        runCatching {
            val connection = (URL(LATEST_RELEASE_API).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 10_000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", USER_AGENT)
            }
            try {
                if (connection.responseCode != HttpURLConnection.HTTP_OK) return@runCatching null
                val body = connection.inputStream.bufferedReader().use { it.readText() }
                val json = JSONObject(body)
                val tag = json.optString("tag_name").removePrefix("v")
                if (tag.isBlank()) return@runCatching null
                val assets = json.optJSONArray("assets") ?: return@runCatching null
                var apkUrl: String? = null
                for (i in 0 until assets.length()) {
                    val asset = assets.optJSONObject(i) ?: continue
                    if (asset.optString("name").endsWith(".apk", ignoreCase = true)) {
                        apkUrl = asset.optString("browser_download_url")
                        break
                    }
                }
                val url = apkUrl ?: return@runCatching null
                ReleaseInfo(version = tag, apkDownloadUrl = url)
            } finally {
                connection.disconnect()
            }
        }.getOrNull()

    /** remote が current より新しければ true（"2.0.1" のような数値ドット形式で比較） */
    fun isNewer(remote: String, current: String): Boolean {
        val r = parseVersion(remote)
        val c = parseVersion(current)
        val size = maxOf(r.size, c.size)
        for (i in 0 until size) {
            val rv = r.getOrElse(i) { 0 }
            val cv = c.getOrElse(i) { 0 }
            if (rv != cv) return rv > cv
        }
        return false
    }

    private fun parseVersion(v: String): List<Int> =
        v.removePrefix("v").split(".").map { part ->
            part.takeWhile { it.isDigit() }.toIntOrNull() ?: 0
        }

    /** APK をキャッシュ（cacheDir/updates/update.apk）へダウンロードする */
    suspend fun downloadApk(context: Context, downloadUrl: String): File? =
        withContext(Dispatchers.IO) {
            runCatching {
                val dir = File(context.cacheDir, "updates").apply { mkdirs() }
                val target = File(dir, "update.apk")
                val connection = (URL(downloadUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15_000
                    readTimeout = 30_000
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", USER_AGENT)
                }
                try {
                    connection.inputStream.use { input ->
                        target.outputStream().use { output -> input.copyTo(output) }
                    }
                } finally {
                    connection.disconnect()
                }
                target
            }.getOrNull()
        }

    /** このアプリに「不明なアプリのインストール」が許可されているか */
    fun canInstallPackages(context: Context): Boolean =
        context.packageManager.canRequestPackageInstalls()

    /** 許可を取りに行く設定画面への Intent */
    fun unknownSourcesSettingsIntent(context: Context): Intent =
        Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}")
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** FileProvider 経由で APK インストールを起動する Intent */
    fun installIntent(context: Context, apkFile: File): Intent {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }
}
