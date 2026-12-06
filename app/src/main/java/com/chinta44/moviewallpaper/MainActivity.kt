package com.chinta44.moviewallpaper

import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.util.Size
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(
                colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()
            ) {
                SettingsScreen()
            }
        }
    }
}

private sealed interface UpdateUiState {
    data object Idle : UpdateUiState
    data object Checking : UpdateUiState
    data class Available(val info: UpdateChecker.ReleaseInfo) : UpdateUiState
    data object Downloading : UpdateUiState
    data class Failed(val message: String) : UpdateUiState
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var videos by remember { mutableStateOf<List<Uri>>(emptyList()) }
    var activeIndex by remember { mutableStateOf(0) }
    var fitMode by remember { mutableStateOf(WallpaperPreferences.FIT_MODE_CROP) }
    var dailyRotation by remember { mutableStateOf(false) }
    var playbackError by remember { mutableStateOf<String?>(null) }
    var pickerMessage by remember { mutableStateOf<String?>(null) }
    var updateState by remember { mutableStateOf<UpdateUiState>(UpdateUiState.Idle) }

    fun refresh() {
        videos = WallpaperPreferences.getVideoUris(context)
        activeIndex = WallpaperPreferences.getActiveIndex(context)
        fitMode = WallpaperPreferences.getFitMode(context)
        dailyRotation = WallpaperPreferences.isDailyRotationEnabled(context)
        playbackError = WallpaperPreferences.getPlaybackError(context)
    }

    LaunchedEffect(Unit) { refresh() }

    val activity = context as? ComponentActivity
    DisposableEffect(activity) {
        val lifecycle = activity?.lifecycle
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) refresh()
        }
        lifecycle?.addObserver(observer)
        onDispose { lifecycle?.removeObserver(observer) }
    }

    // 画面を開いたときにアップデート確認
    LaunchedEffect(Unit) {
        updateState = UpdateUiState.Checking
        val latest = UpdateChecker.fetchLatestRelease()
        val installed = UpdateChecker.installedVersionName(context)
        updateState = when {
            latest == null -> UpdateUiState.Idle
            UpdateChecker.isNewer(latest.version, installed) ->
                UpdateUiState.Available(latest)
            else -> UpdateUiState.Idle
        }
    }

    // 動画選択は Android Photo Picker（動画のみ）を使う。
    // ドキュメントピッカーと違い、動画だけがサムネイル付きで並び、
    // 選択できない画像ファイルがグレー表示で混ざることもない
    val pickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            // Photo Picker の URI は takePersistableUriPermission が使えない
            // （SecurityException になる）が、読み取り許可はシステム側で保持されるため
            // 永続化をスキップしてそのまま登録する。
            // それ以外の URI（旧 SAF 登録や古い端末でのフォールバック選択）は、
            // 永続化権限が取れていないと壁紙サービス側で再生時にアクセスできず
            // 失敗するため、取得できた場合だけ登録する
            val granted = isPhotoPickerUri(uri) || runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }.isSuccess
            if (!granted) {
                pickerMessage =
                    "動画へのアクセス許可を取得できませんでした。端末の保存場所にある動画を選び直してください。"
                return@rememberLauncherForActivityResult
            }
            pickerMessage = null
            val index = WallpaperPreferences.addVideo(context, uri)
            WallpaperPreferences.setActiveIndex(context, index)
            WallpaperPreferences.setLastShownDate(
                context, java.time.LocalDate.now().toString()
            )
            refresh()
        }
    }

    val activeUri = videos.getOrNull(activeIndex)

    Column(modifier = Modifier.fillMaxSize()) {
        TopAppBar(title = { Text("動画壁紙の設定") })
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // バージョンと状態
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = "バージョン ${UpdateChecker.installedVersionName(context)}",
                        style = MaterialTheme.typography.titleMedium
                    )
                    if (playbackError != null) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            text = "壁紙の状態: $playbackError",
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }

            // アップデートバナー
            when (val state = updateState) {
                is UpdateUiState.Available -> {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Text("新しいバージョン ${state.info.version} があります")
                            Spacer(Modifier.height(8.dp))
                            Button(onClick = {
                                if (!UpdateChecker.canInstallPackages(context)) {
                                    context.startActivity(
                                        UpdateChecker.unknownSourcesSettingsIntent(context)
                                    )
                                    return@Button
                                }
                                updateState = UpdateUiState.Downloading
                                scope.launch {
                                    val file = UpdateChecker.downloadApk(
                                        context, state.info.apkDownloadUrl
                                    )
                                    if (file != null) {
                                        context.startActivity(
                                            UpdateChecker.installIntent(context, file)
                                        )
                                        updateState = UpdateUiState.Idle
                                    } else {
                                        updateState = UpdateUiState.Failed("ダウンロードに失敗しました")
                                    }
                                }
                            }) {
                                Text("アップデートをダウンロード")
                            }
                            Text(
                                text = "※ 未署名の APK はインストールできません。署名済みリリースでのみ更新できます。",
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                    }
                }
                is UpdateUiState.Downloading -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator()
                        Spacer(Modifier.padding(8.dp))
                        Text("ダウンロード中…")
                    }
                }
                is UpdateUiState.Failed -> {
                    Text(
                        text = state.message,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                else -> Unit
            }

            // プレビュー
            if (activeUri != null) {
                Text("プレビュー", style = MaterialTheme.typography.titleMedium)
                VideoPreview(uri = activeUri, fitMode = fitMode)
            }

            // 動画リスト
            Text("登録済みの動画", style = MaterialTheme.typography.titleMedium)
            if (videos.isEmpty()) {
                Text("まだ動画が登録されていません。下のボタンから追加してください。")
            }
            videos.forEachIndexed { index, uri ->
                Card(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        VideoThumbnail(uri = uri)
                        Spacer(Modifier.size(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(queryDisplayName(context, uri))
                            if (index == activeIndex) {
                                Text(
                                    text = "表示中",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                        if (index != activeIndex) {
                            TextButton(onClick = {
                                WallpaperPreferences.setActiveIndex(context, index)
                                refresh()
                            }) { Text("表示する") }
                        }
                        TextButton(onClick = {
                            // Photo Picker URI には永続化権限が無いので解放も不要
                            if (!isPhotoPickerUri(uri)) {
                                runCatching {
                                    context.contentResolver.releasePersistableUriPermission(
                                        uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                                    )
                                }
                            }
                            WallpaperPreferences.removeVideo(context, uri)
                            refresh()
                        }) { Text("削除") }
                    }
                }
            }
            Button(
                onClick = {
                    pickerLauncher.launch(
                        PickVisualMediaRequest(
                            ActivityResultContracts.PickVisualMedia.VideoOnly
                        )
                    )
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("動画を追加")
            }
            if (pickerMessage != null) {
                Text(
                    text = pickerMessage!!,
                    color = MaterialTheme.colorScheme.error
                )
            }

            // フィット方法
            Text("表示方法", style = MaterialTheme.typography.titleMedium)
            Row(verticalAlignment = Alignment.CenterVertically) {
                RadioButton(
                    selected = fitMode == WallpaperPreferences.FIT_MODE_CROP,
                    onClick = {
                        WallpaperPreferences.setFitMode(context, WallpaperPreferences.FIT_MODE_CROP)
                        refresh()
                    }
                )
                Text("画面いっぱい（crop）")
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                RadioButton(
                    selected = fitMode == WallpaperPreferences.FIT_MODE_FIT,
                    onClick = {
                        WallpaperPreferences.setFitMode(context, WallpaperPreferences.FIT_MODE_FIT)
                        refresh()
                    }
                )
                Text("全体を表示（fit）")
            }

            // 日替わり切替
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("日替わり自動切替")
                    Text(
                        text = "日付が変わったら次の動画へ切り替えます",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
                Switch(
                    checked = dailyRotation,
                    onCheckedChange = { enabled ->
                        WallpaperPreferences.setDailyRotationEnabled(context, enabled)
                        if (enabled) {
                            WallpaperPreferences.setLastShownDate(
                                context, java.time.LocalDate.now().toString()
                            )
                        }
                        refresh()
                    }
                )
            }

            // 壁紙として設定
            OutlinedButton(
                onClick = { openWallpaperPicker(context) },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("このアプリを壁紙に設定")
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun VideoPreview(uri: Uri, fitMode: String) {
    val context = LocalContext.current
    val player = remember(uri) {
        createSilentPlayer(context).apply {
            setMediaItem(MediaItem.fromUri(uri))
            repeatMode = Player.REPEAT_MODE_ALL
            prepare()
            playWhenReady = true
        }
    }
    DisposableEffect(player) {
        onDispose { player.release() }
    }
    AndroidView(
        factory = { ctx ->
            PlayerView(ctx).apply { useController = false }
        },
        update = { view ->
            view.player = player
            view.resizeMode = if (fitMode == WallpaperPreferences.FIT_MODE_CROP) {
                AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            } else {
                AspectRatioFrameLayout.RESIZE_MODE_FIT
            }
        },
        modifier = Modifier
            .fillMaxWidth()
            .height(240.dp)
    )
}

/** 登録済み動画のサムネイル（取得できるまで・できない場合はプレースホルダ） */
@Composable
private fun VideoThumbnail(uri: Uri) {
    val context = LocalContext.current
    var bitmap by remember(uri) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(uri) {
        bitmap = withContext(Dispatchers.IO) { loadVideoThumbnail(context, uri) }
    }
    val shape = RoundedCornerShape(8.dp)
    val current = bitmap
    if (current != null) {
        Image(
            bitmap = current.asImageBitmap(),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .size(56.dp)
                .clip(shape)
        )
    } else {
        Box(
            modifier = Modifier
                .size(56.dp)
                .clip(shape)
                .background(MaterialTheme.colorScheme.surfaceVariant)
        )
    }
}

/** API 29+ は ContentResolver.loadThumbnail、それ未満は MediaMetadataRetriever で取得 */
private fun loadVideoThumbnail(context: Context, uri: Uri): Bitmap? = runCatching {
    if (Build.VERSION.SDK_INT >= 29) {
        context.contentResolver.loadThumbnail(uri, Size(192, 192), null)
    } else {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            retriever.frameAtTime
        } finally {
            retriever.release()
        }
    }
}.getOrNull()

/**
 * Android Photo Picker が返した URI かどうかを authority で判別する。
 * - システム版（Android 13+）: content://media/picker/... や picker_get_content
 * - バックポート版: authority に photopicker を含む
 * これらは takePersistableUriPermission の対象外で、読み取り許可は
 * システム側で保持される。SAF の URI（ドキュメントプロバイダ）とは区別する。
 */
private fun isPhotoPickerUri(uri: Uri): Boolean {
    val authority = uri.authority ?: return false
    if (authority.contains("photopicker")) return true
    return authority == "media" &&
        uri.pathSegments.firstOrNull()?.startsWith("picker") == true
}

private fun queryDisplayName(context: Context, uri: Uri): String {
    var name: String? = null
    try {
        context.contentResolver.query(
            uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) name = cursor.getString(idx)
            }
        }
    } catch (_: Exception) {
        // 権限切れ等で読めない場合は URI の末尾で代用する
    }
    return name ?: uri.lastPathSegment ?: uri.toString()
}

private fun openWallpaperPicker(context: Context) {
    val component = ComponentName(context, MovieWallpaperService::class.java)
    val intent = Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER)
        .putExtra(WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT, component)
    try {
        context.startActivity(intent)
    } catch (_: Exception) {
        runCatching {
            context.startActivity(Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER))
        }
    }
}
