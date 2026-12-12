package com.yagay.ycoda

import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import coil.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.resume

class MainActivity : ComponentActivity() {
    private var pluginFileRequest: CancellableContinuation<Uri?>? = null
    private val pluginFiles = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val request = pluginFileRequest
        pluginFileRequest = null
        if (request?.isActive == true) request.resume(uri)
    }
    private var controller by mutableStateOf<MediaController?>(null)
    private lateinit var connection: com.google.common.util.concurrent.ListenableFuture<MediaController>
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        connection = MediaController.Builder(this, SessionToken(this, ComponentName(this, PlaybackService::class.java))).buildAsync()
        connection.addListener({ runCatching { controller = connection.get() } }, mainExecutor)
        setContent { MaterialTheme(colorScheme = if (androidx.compose.foundation.isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) { Screen() } }
    }
    override fun onDestroy() {
        pluginFileRequest?.cancel()
        pluginFileRequest = null
        MediaController.releaseFuture(connection)
        super.onDestroy()
    }
    internal suspend fun pickPluginFile(types: Array<String>): Uri? = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { continuation ->
            check(!isFinishing && !isDestroyed && pluginFileRequest == null) { "文件选择器正在使用或已关闭" }
            pluginFileRequest = continuation
            try {
                pluginFiles.launch(types)
            } catch (error: Exception) {
                pluginFileRequest = null
                continuation.resume(null)
            }
        }
    }
    @Composable private fun Screen() {
        val scope = rememberCoroutineScope()
        val prefs = remember { getSharedPreferences("library", MODE_PRIVATE) }
        val registry = remember { PluginRegistry(applicationContext) }
        var installed by remember { mutableStateOf(emptyList<PluginRegistry.Installed>()) }
        var pending by remember { mutableStateOf<PluginRegistry.Candidate?>(null) }
        var exportPluginId by rememberSaveable { mutableStateOf<String?>(null) }
        val catalogStore = remember { PluginCatalogStore(applicationContext) }
        var catalogs by remember { mutableStateOf(emptyList<PluginCatalog>()) }
        var catalogDialog by remember { mutableStateOf(false) }
        var catalogUrl by rememberSaveable { mutableStateOf("") }
        LaunchedEffect(catalogStore) {
            try { catalogs = withContext(Dispatchers.IO) { catalogStore.load() } }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { /* Import remains available. */ }
        }
        var lxScript by remember { mutableStateOf<String?>(null) }
        var lxHosts by remember { mutableStateOf("") }
        var registrationRevision by remember { mutableIntStateOf(0) }
        var registration by remember(installed, registrationRevision) {
            mutableStateOf(SourceRegistrationResult(checking = installed.any { it.enabled }))
        }
        val sources = registration.sources
        LaunchedEffect(installed, registrationRevision) {
            registration = registerPlugins(this@MainActivity, installed)
        }
        var accountSource by remember { mutableStateOf<PluginSource?>(null) }
        var cloudUploadSource by remember { mutableStateOf<PluginSource?>(null) }
        val playlistStore = remember { LocalPlaylists(applicationContext) }
        val autoMixPrefs = remember { getSharedPreferences("automix", MODE_PRIVATE) }
        var autoMixEnabled by remember { mutableStateOf(autoMixPrefs.getBoolean("enabled", false)) }
        var beatAlignment by remember { mutableStateOf(autoMixPrefs.getBoolean("beatAlignment", true)) }
        var fadeSeconds by remember { mutableIntStateOf(autoMixPrefs.getInt("seconds", 8).coerceIn(3, 20)) }
        val playlistUpdates = remember { Mutex() }
        val librarySync = remember { LibrarySync(applicationContext) }
        var syncFolder by remember { mutableStateOf(librarySync.folder) }
        var syncing by remember { mutableStateOf(false) }
        var syncMessage by remember { mutableStateOf("") }
        val downloadStore = remember { MusicDownloads(applicationContext) }
        var downloads by remember { mutableStateOf(emptyList<MusicDownloads.Entry>()) }
        var removingDownload by remember { mutableStateOf<MusicDownloads.Entry?>(null) }
        var playlists by remember { mutableStateOf(emptyList<LocalPlaylist>()) }
        var selectedPlaylist by remember { mutableStateOf<String?>(null) }
        var playlistSong by remember { mutableStateOf<JSONObject?>(null) }
        var nameDialog by remember { mutableStateOf(false) }
        var renamingPlaylist by remember { mutableStateOf<String?>(null) }
        var playlistName by remember { mutableStateOf("") }
        var deletingPlaylist by remember { mutableStateOf<LocalPlaylist?>(null) }
        var query by remember { mutableStateOf("") }
        var searchSourceKey by rememberSaveable { mutableStateOf<String?>(null) }
        var searchSourceMenu by remember { mutableStateOf(false) }
        var playbackAccountPrompt by remember { mutableStateOf<PluginSource?>(null) }
        val searchableSources = sources.filter { it.supports("search@1", "searchSongs") }
        fun sourceKey(source: PluginSource) = source.plugin.id + ":" + source.id
        val selectedSearchSource = searchableSources.firstOrNull { sourceKey(it) == searchSourceKey }
        var songs by remember { mutableStateOf(emptyList<JSONObject>()) }
        var favorites by remember { mutableStateOf(readList(prefs.getString("favorites", "[]")!!)) }
        var history by remember { mutableStateOf(readList(prefs.getString("history", "[]")!!)) }
        var tab by remember { mutableIntStateOf(0) }
        var busy by remember { mutableStateOf(false) }
        var error by remember { mutableStateOf("") }
        var playing by remember { mutableStateOf(false) }
        var title by remember { mutableStateOf("") }
        var position by remember { mutableLongStateOf(0) }
        var duration by remember { mutableLongStateOf(0) }
        var lyrics by remember { mutableStateOf(emptyList<LyricLine>()) }
        var currentSong by remember { mutableStateOf<JSONObject?>(null) }
        var activeMediaId by remember { mutableStateOf<String?>(null) }
        val queuedTracks = remember { mutableStateMapOf<String, JSONObject>() }
        LaunchedEffect(tab, downloadStore) {
            do {
                try {
                    downloads = withContext(Dispatchers.IO) { downloadStore.read() }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    error = failure.message ?: "无法读取下载"
                }
                if (tab == 1) delay(1500)
            } while (tab == 1)
        }
        LaunchedEffect(registry) {
            runCatching { withContext(Dispatchers.IO) { registry.load() } }
                .onSuccess { installed = it }
                .onFailure { error = it.message ?: "无法读取已安装插件" }
        }
        LaunchedEffect(playlistStore) {
            try {
                playlists = withContext(Dispatchers.IO) { playlistStore.read() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failure.message ?: "无法读取本地歌单"
            }
        }
        fun updatePlaylists(change: () -> List<LocalPlaylist>) {
            if (syncing) return
            scope.launch {
                try {
                    playlistUpdates.withLock { playlists = withContext(Dispatchers.IO) { change() } }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    error = failure.message ?: "无法更新本地歌单"
                }
            }
        }
        val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) scope.launch {
                runCatching { withContext(Dispatchers.IO) { checkNotNull(contentResolver.openInputStream(uri)).use(registry::inspect) } }
                    .onSuccess { pending = it }.onFailure { error = it.message ?: "导入失败" }
            }
        }
        fun addCatalog(read: () -> PluginCatalog) {
            if (busy) return
            scope.launch {
                busy = true
                error = ""
                try {
                    catalogs = withContext(Dispatchers.IO) { catalogStore.add(read()) }
                    catalogDialog = false
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) { error = "插件源导入失败：" + (failure.message ?: failure.javaClass.simpleName) }
                finally { busy = false }
            }
        }
        val catalogImporter = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) addCatalog {
                checkNotNull(contentResolver.openInputStream(uri)).use(PluginCatalog::read)
            }
        }
        fun refreshCatalog(catalog: PluginCatalog) {
            val address = PluginCatalog.refreshAddress(catalog)
            if (address == null) {
                error = "无法自动识别索引地址，请重新导入最新 JSON"
                return
            }
            addCatalog { PluginCatalog.fetch(address) }
        }
        fun installFromCatalog(entry: PluginCatalog.Entry) {
            if (busy || pending != null) return
            scope.launch {
                busy = true
                error = ""
                try {
                    pending = withContext(Dispatchers.IO) { PluginCatalog.download(entry, registry) }
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (failure: Exception) {
                    error = "插件下载失败：" + (failure.message ?: failure.javaClass.simpleName)
                    PluginDiagnostics.record(entry.id, "", "catalog.download", if (failure.message.orEmpty().contains("SHA-256")) "hash_mismatch" else failure.javaClass.simpleName)
                }
                finally { busy = false }
            }
        }
        val exporter = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
            val id = exportPluginId
            exportPluginId = null
            if (uri != null && id != null) scope.launch {
                busy = true
                error = ""
                try {
                    withContext(Dispatchers.IO) {
                        val bytes = registry.exportArchive(id)
                        checkNotNull(contentResolver.openOutputStream(uri, "wt")) { "无法打开保存位置" }
                            .use { it.write(bytes) }
                    }
                    android.widget.Toast.makeText(this@MainActivity, "插件导出成功", android.widget.Toast.LENGTH_SHORT).show()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    error = "插件导出失败：" + (failure.message ?: failure.javaClass.simpleName)
                } finally {
                    busy = false
                }
            }
        }
        val lxImporter = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) scope.launch {
                try {
                    lxScript = withContext(Dispatchers.IO) { checkNotNull(contentResolver.openInputStream(uri)).use(LxSource::read) }
                    lxHosts = ""
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    error = failure.message ?: "无法导入洛雪脚本"
                }
            }
        }
        val cloudPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            val source = cloudUploadSource
            cloudUploadSource = null
            if (source != null && uri != null) scope.launch {
                busy = true
                error = ""
                try {
                    PluginHost(this@MainActivity, source.plugin)
                        .uploadCloudAudio(source.id, PluginFile(contentResolver, uri))
                    android.widget.Toast.makeText(this@MainActivity, "云盘上传完成", android.widget.Toast.LENGTH_SHORT).show()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    error = failure.message ?: "云盘上传失败"
                } finally {
                    busy = false
                }
            }
        }
        val syncPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        contentResolver.takePersistableUriPermission(uri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                        librarySync.connect(uri)
                    }
                    syncFolder = uri
                    syncMessage = "已选择共享目录"
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    error = failure.message ?: "无法连接共享目录"
                }
            }
        }
        fun synchronizeLibrary() {
            val folder = syncFolder ?: return
            if (syncing) return
            syncing = true
            syncMessage = "正在同步收藏和本地歌单"
            scope.launch {
                try {
                    playlistUpdates.withLock {
                        val currentFavorites = favorites
                        val update = withContext(Dispatchers.IO) {
                            val result = librarySync.synchronize(folder, currentFavorites, playlistStore.read())
                            playlistStore.replace(result.playlists)
                            check(prefs.edit().putString("favorites", JSONArray(result.favorites).toString()).commit())
                            librarySync.confirm(result)
                            result
                        }
                        playlists = update.playlists
                        favorites = update.favorites
                    }
                    syncMessage = "资料库同步完成"
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    syncMessage = failure.message ?: "资料库同步失败"
                } finally {
                    syncing = false
                }
            }
        }
        fun changePlugins(change: () -> Unit) {
            if (busy) return
            scope.launch {
                busy = true
                try {
                    installed = withContext(Dispatchers.IO) {
                        change()
                        registry.load()
                    }
                    pending = null
                    songs = emptyList()
                    error = ""
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    error = failure.message ?: "插件操作失败"
                } finally {
                    busy = false
                }
            }
        }
        fun save(key: String, list: List<JSONObject>) { prefs.edit().putString(key, JSONArray(list).toString()).apply() }
        fun setFavorite(song: JSONObject, selected: Boolean) {
            if (syncing) return
            val remaining = favorites.filter { !sameSong(it, song) }
            favorites = if (selected) listOf(song) + remaining else remaining
            save("favorites", favorites)
        }
        fun performSearch() {
            if (registration.checking) {
                error = "正在初始化音源，请稍后搜索"
                return
            }
            if (sources.none { it.supports("search@1", "searchSongs") }) {
                error = if (sources.any { "playback.audio@1" in it.capabilities }) "当前音源仅提供播放接口，请安装支持歌曲搜索的平台插件" else "请先在插件管理启用支持搜索的插件"
                return
            }
            if (query.isBlank() || busy) return
            val keyword = query.trim()
            scope.launch {
                busy = true; error = ""
                try {
                    val result = searchPlugins(this@MainActivity, selectedSearchSource?.let { listOf(it) } ?: searchableSources, keyword)
                    songs = result.songs
                    if (result.failed > 0) error = result.errors.joinToString("\n")
                    else if (songs.isEmpty()) error = "未找到歌曲"
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) { error = e.message ?: "搜索失败" } finally { busy = false }
            }
        }
        fun route(song: JSONObject): PluginSource? {
            val pluginId = song.optString("_ycodaPlugin")
            val sourceId = song.optString("_ycodaSource", song.optString("source"))
            val identified = sources.firstOrNull { candidate ->
                candidate.id == sourceId && (pluginId.isEmpty() || candidate.plugin.id == pluginId)
            }
            if (identified != null || pluginId.isNotEmpty() || sourceId.isNotEmpty()) return identified
            val previewHost = song.optJSONObject("data")?.optString("preview")?.let(Uri::parse)?.host
            if (previewHost?.let { it.endsWith(".apple.com") || it.endsWith(".mzstatic.com") } == true) {
                sources.firstOrNull { it.id == "sample-previews" && it.plugin.id == "sample-previews" }?.let { return it }
            }
            return sources.singleOrNull()
        }
        fun pluginSong(song: JSONObject) = JSONObject(song.toString()).apply { remove("_ycodaPlugin"); remove("_ycodaSource") }
        suspend fun resolveAudio(song: JSONObject, source: PluginSource): JSONObject {
            val track = pluginSong(song)
            val candidates = PluginAudioRoutes.candidates(track, source, sources)
            val failures = mutableListOf<String>()
            var membershipSource: PluginSource? = null
            for ((candidate, payload) in candidates) {
                try {
                    val args = JSONArray().put(payload).put("standard")
                    val result = PluginHost(this@MainActivity, candidate.plugin)
                        .invoke("playback.audio@1", "getAudioSource", args, candidate.id) as JSONObject
                    require(result.isNull("encryption")) { "不支持受保护的音频格式" }
                    val url = Uri.parse(result.getString("url"))
                    require(url.scheme == "https" && !url.host.isNullOrBlank()) { "音源未返回 HTTPS 播放地址" }
                    return result
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    if (failure is PluginCallException && failure.code == "membership-required" && membershipSource == null)
                        membershipSource = candidate
                    failures.add(candidate.name + "：" + (failure.message ?: "播放解析失败").take(160))
                }
            }
            playbackAccountPrompt = membershipSource
            error(if (failures.isEmpty()) "没有兼容的播放音源" else failures.joinToString("\n"))
        }
        suspend fun resolveLyrics(song: JSONObject, source: PluginSource): JSONObject? {
            val track = pluginSong(song)
            val lxTrack = LxSource.track(track, source.id)
            val mapped = if (lxTrack == null) emptyList() else sources.filter { it.plugin.manifest.optBoolean("lx") }
            for (candidate in listOf(source) + mapped) {
                try {
                    val payload = if (candidate == source) track else checkNotNull(lxTrack)
                    val result = PluginHost(this@MainActivity, candidate.plugin)
                        .invoke("lyrics@1", "getLyrics", JSONArray().put(payload), candidate.id) as? JSONObject
                    if (result != null && (result.optString("lrc").isNotBlank() || result.has("main") || result.optBoolean("instrumental"))) return result
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Try the next enabled lyric source for this platform.
                }
            }
            return null
        }
        fun download(song: JSONObject) {
            val trackSource = route(song) ?: run { error = "请先启用对应插件"; return }
            if (busy) return
            scope.launch {
                busy = true
                error = ""
                try {
                    val result = resolveAudio(song, trackSource)
                    downloads = withContext(Dispatchers.IO) {
                        downloadStore.enqueue(song, Uri.parse(result.getString("url")), result.optString("format"))
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    error = failure.message ?: "无法下载歌曲"
                } finally {
                    busy = false
                }
            }
        }
        fun play(song: JSONObject, offlineUri: Uri? = null, enqueue: Boolean = false) {
            val trackSource = route(song)
            val savedUri = offlineUri ?: downloads.firstOrNull { sameSong(it.song, song) && it.uri != null }?.uri
            if (trackSource == null && savedUri == null) {
                error = "请先启用对应插件"
                return
            }
            val player = controller ?: run { error = "播放器尚未连接"; return }
            if (busy) return
            scope.launch {
                busy = true; error = ""
                try {
                    val uri = savedUri ?: Uri.parse(resolveAudio(song, checkNotNull(trackSource)).getString("url")).also {
                        require(it.scheme == "https" && !it.host.isNullOrBlank())
                    }
                    val metadata = MediaMetadata.Builder().setTitle(song.optString("title")).setArtist(artist(song))
                        .setArtworkUri(song.optString("coverUrl").takeIf { it.startsWith("https://") }?.let(Uri::parse)).build()
                    val id = java.util.UUID.randomUUID().toString()
                    val item = MediaItem.Builder().setMediaId(id).setUri(uri).setMediaMetadata(metadata).build()
                    if (enqueue && player.mediaItemCount > 0) {
                        queuedTracks[id] = song
                        player.addMediaItem(item)
                        if (player.playbackState == androidx.media3.common.Player.STATE_ENDED) player.seekToNextMediaItem()
                    } else {
                        queuedTracks.clear()
                        queuedTracks[id] = song
                        player.setMediaItem(item)
                        player.prepare()
                        player.play()
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) { error = e.message ?: "播放失败" } finally { busy = false }
            }
        }
        LaunchedEffect(activeMediaId) {
            val song = activeMediaId?.let(queuedTracks::get) ?: return@LaunchedEffect
            currentSong = song
            history = (listOf(song) + history.filter { !sameSong(it, song) }).take(1000)
            save("history", history)
            lyrics = emptyList()
            val source = route(song) ?: return@LaunchedEffect
            resolveLyrics(song, source)?.let { result ->
                lyrics = withContext(Dispatchers.Default) {
                    val main = result.optJSONObject("main")
                    val format = main?.optString("format").orEmpty()
                    val packed = main?.optString("text").orEmpty()
                    val timed = if (main?.optBoolean("encrypted") == true) {
                        runCatching { PluginLyrics.decrypt(format, packed) }.getOrDefault("")
                    } else packed
                    Lyrics.parse(result.optString("lrc"), format, timed, result.optString("translation"), result.optString("romanization"))
                }
            }
        }
        LaunchedEffect(controller) {
            while (true) {
                controller?.let { playing = it.isPlaying; title = it.mediaMetadata.title?.toString() ?: ""; position = it.currentPosition.coerceAtLeast(0); duration = it.duration.coerceAtLeast(0)
                    activeMediaId = it.currentMediaItem?.mediaId
                    it.playerError?.let { e -> error = e.message ?: "播放错误" } }
                delay(if (tab == 3 && playing) 50 else 350)
            }
        }
        pending?.let { candidate ->
            val plugin = candidate.plugin
            AlertDialog(onDismissRequest={pending=null},title={Text("启用第三方插件？")},text={
                val signature = plugin.signerFingerprint?.let { "签名已验证\n签名者指纹：$it" } ?: "未提供作者签名"
                Text(plugin.id + "\n" + signature + "\n权限：" + (plugin.manifest.optJSONArray("permissions") ?: JSONArray()) +
                    "\n网络域名：" + plugin.hosts.joinToString() +
                    (if ("*" in plugin.hosts) "\n警告：此插件申请访问所有 HTTPS 域名，请仔细确认来源。" else "") +
                    "\n仅安装你信任的插件。")
            },
                confirmButton={TextButton(enabled=!busy,onClick={changePlugins { registry.install(candidate) }}){Text("启用")}},
                dismissButton={TextButton(onClick={pending=null}){Text("取消")}})
        }
        if (catalogDialog) {
            AlertDialog(onDismissRequest = { if (!busy) catalogDialog = false },
                title = { Text("添加插件源") },
                text = {
                    Column {
                        OutlinedTextField(catalogUrl, { catalogUrl = it.take(2048) }, label = { Text("HTTPS index.json 地址") }, singleLine = true)
                        Text("插件源仅提供下载清单。安装时会校验 SHA-256 并要求确认插件权限。")
                        TextButton(enabled = !busy, onClick = { catalogDialog = false; catalogImporter.launch(arrayOf("*/*")) }) { Text("从本地 JSON 文件导入") }
                        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                        if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
                    }
                },
                confirmButton = { TextButton(enabled = !busy && catalogUrl.isNotBlank(), onClick = {
                    val url = catalogUrl.trim()
                    addCatalog { PluginCatalog.fetch(url) }
                }) { Text("添加") } },
                dismissButton = { TextButton(enabled = !busy, onClick = { catalogDialog = false }) { Text("取消") } })
        }
        lxScript?.let { script ->
            AlertDialog(
                onDismissRequest = { lxScript = null },
                title = { Text("洛雪音源的网络权限") },
                text = {
                    OutlinedTextField(lxHosts, { lxHosts = it.take(2048) }, label = { Text("允许的 HTTPS 域名，逗号分隔") })
                },
                confirmButton = {
                    TextButton(onClick = {
                        val hosts = lxHosts
                        scope.launch {
                            try {
                                pending = withContext(Dispatchers.IO) {
                                    registry.inspect(LxSource.archive(this@MainActivity, script, hosts).inputStream())
                                }
                                lxScript = null
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                lxScript = null
                                error = failure.message ?: "无法安装洛雪音源"
                            }
                        }
                    }) { Text("下一步") }
                },
                dismissButton = { TextButton(onClick = { lxScript = null }) { Text("取消") } }
            )
        }
        playbackAccountPrompt?.let { source ->
            AlertDialog(onDismissRequest = { playbackAccountPrompt = null },
                title = { Text(source.name + " 播放权限") },
                text = { Text("平台要求相应会员权益。请检查账号登录状态和该歌曲的授权，或选择其他有权播放的歌曲。") },
                confirmButton = { TextButton(onClick = {
                    playbackAccountPrompt = null
                    accountSource = source
                }, enabled = "auth@1" in source.capabilities) { Text("查看平台账号") } },
                dismissButton = { TextButton(onClick = { playbackAccountPrompt = null }) { Text("关闭") } })
        }
        accountSource?.let { PluginAccountDialog(this@MainActivity, it) { accountSource = null } }
        if (nameDialog) {
            AlertDialog(
                onDismissRequest = { nameDialog = false; playlistSong = null },
                title = { Text(if (renamingPlaylist == null) "新建歌单" else "重命名歌单") },
                text = { OutlinedTextField(playlistName, { playlistName = it.take(80) }, label = { Text("歌单名称") }, singleLine = true) },
                confirmButton = {
                    TextButton(enabled = playlistName.isNotBlank(), onClick = {
                        val name = playlistName
                        val id = renamingPlaylist
                        val song = playlistSong
                        updatePlaylists { if (id == null) playlistStore.create(name, song) else playlistStore.rename(id, name) }
                        nameDialog = false
                        playlistSong = null
                    }) { Text("保存") }
                },
                dismissButton = { TextButton(onClick = { nameDialog = false; playlistSong = null }) { Text("取消") } }
            )
        } else playlistSong?.let { song ->
            AlertDialog(
                onDismissRequest = { playlistSong = null },
                title = { Text("添加到歌单") },
                text = {
                    LazyColumn(Modifier.heightIn(max = 300.dp)) {
                        items(playlists, key = { it.id }) { playlist ->
                            TextButton(onClick = {
                                updatePlaylists { playlistStore.addSong(playlist.id, song) }
                                playlistSong = null
                            }) { Text(playlist.name) }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { renamingPlaylist = null; playlistName = ""; nameDialog = true }) { Text("新建歌单") }
                },
                dismissButton = { TextButton(onClick = { playlistSong = null }) { Text("取消") } }
            )
        }
        deletingPlaylist?.let { playlist ->
            AlertDialog(
                onDismissRequest = { deletingPlaylist = null },
                title = { Text("删除歌单？") },
                text = { Text(playlist.name) },
                confirmButton = {
                    TextButton(onClick = {
                        updatePlaylists { playlistStore.delete(playlist.id) }
                        deletingPlaylist = null
                        selectedPlaylist = null
                    }) { Text("删除") }
                },
                dismissButton = { TextButton(onClick = { deletingPlaylist = null }) { Text("取消") } }
            )
        }
        removingDownload?.let { entry ->
            AlertDialog(
                onDismissRequest = { removingDownload = null },
                title = { Text("移除下载？") },
                text = { Text(entry.song.optString("title")) },
                confirmButton = {
                    TextButton(onClick = {
                        removingDownload = null
                        scope.launch {
                            try {
                                downloads = withContext(Dispatchers.IO) { downloadStore.remove(entry.id) }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (failure: Exception) {
                                error = failure.message ?: "无法移除下载"
                            }
                        }
                    }) { Text("移除") }
                },
                dismissButton = { TextButton(onClick = { removingDownload = null }) { Text("取消") } }
            )
        }
        Scaffold(bottomBar={
            Column {
                if (title.isNotBlank()) Surface(tonalElevation=4.dp) {
                    Row(Modifier.fillMaxWidth().padding(12.dp),verticalAlignment=Alignment.CenterVertically) {
                        Text(title, Modifier.weight(1f).clickable { tab=3 },maxLines=1)
                        TextButton(onClick={controller?.let { if(it.isPlaying)it.pause()else it.play() }}) { Text(if(playing)"暂停" else "播放") }
                    }
                }
                NavigationBar { listOf("搜索","资料库","设置","播放","发现").forEachIndexed { i, label ->
                    NavigationBarItem(selected=tab==i,onClick={tab=i},icon={Text(listOf("⌕","♫","⚙","▶","◈")[i])},label={Text(label)})
                } }
            }
        }) { insets ->
            Column(Modifier.fillMaxSize().padding(insets).padding(16.dp)) {
                Text("YCoda",style=MaterialTheme.typography.headlineLarge)
                if (error.isNotBlank()) Text(error,color=MaterialTheme.colorScheme.error)
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                when(tab) {
                    0 -> {
                        Row(verticalAlignment=Alignment.CenterVertically) {
                            OutlinedTextField(query,{query=it},label={Text("歌曲 / 歌手")},singleLine=true,modifier=Modifier.weight(1f))
                            TextButton(onClick={performSearch()},enabled=!busy){Text("搜索")}
                        }
                        val searchable = sources.filter { it.supports("search@1", "searchSongs") }
                        Text(when {
                            registration.checking -> "正在初始化音乐音源…"
                            sources.isEmpty() -> "没有已注册音源，请检查插件管理"
                            searchable.isEmpty() -> "当前仅有非搜索音源，请安装支持搜索的平台插件"
                            else -> "搜索音源：" + searchable.joinToString { it.name }
                        }, style=MaterialTheme.typography.labelMedium)
                        if (searchableSources.isNotEmpty()) {
                            Box {
                                TextButton(enabled = !busy, onClick = { searchSourceMenu = true }) {
                                    Text("搜索范围：" + (selectedSearchSource?.name ?: "全部平台"))
                                }
                                DropdownMenu(expanded = searchSourceMenu, onDismissRequest = { searchSourceMenu = false }) {
                                    DropdownMenuItem(text = { Text("全部平台") }, onClick = {
                                        searchSourceKey = null
                                        searchSourceMenu = false
                                        songs = emptyList()
                                        error = ""
                                    })
                                    searchableSources.forEach { source ->
                                        DropdownMenuItem(text = { Text(source.name) }, onClick = {
                                            searchSourceKey = sourceKey(source)
                                            searchSourceMenu = false
                                            songs = emptyList()
                                            error = ""
                                        })
                                    }
                                }
                            }
                        }
                        if (registration.failures.isNotEmpty()) Text("部分插件初始化失败，请在插件管理查看详情", color=MaterialTheme.colorScheme.error)
                        LazyColumn { items(songs) { song ->
                            SongRow(song,{play(song)},{setFavorite(song, true)}, addToPlaylist = { playlistSong = song }, download = { download(song) }, enqueue = { play(song, enqueue = true) })
                        } }
                    }
                    1 -> {
                        val playlist = playlists.firstOrNull { it.id == selectedPlaylist }
                        LazyColumn {
                            if (playlist == null) {
                                item {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text("本地歌单", Modifier.weight(1f), style = MaterialTheme.typography.titleLarge)
                                        TextButton(onClick = {
                                            renamingPlaylist = null
                                            playlistName = ""
                                            nameDialog = true
                                        }) { Text("新建歌单") }
                                    }
                                }
                                items(playlists, key = { "playlist-" + it.id }) { list ->
                                    TextButton(onClick = { selectedPlaylist = list.id }) { Text("${list.name} · ${list.songs.size} 首") }
                                }
                                if (downloads.isNotEmpty()) item { Text("下载", style = MaterialTheme.typography.titleLarge) }
                                items(downloads, key = { "download-" + it.id }) { entry ->
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        TextButton(enabled = entry.uri != null, onClick = { play(entry.song, entry.uri) }, modifier = Modifier.weight(1f)) {
                                            Text(entry.song.optString("title") + " · " + entry.label)
                                        }
                                        TextButton(onClick = { removingDownload = entry }) { Text("移除") }
                                    }
                                }
                                item { Text("收藏", style = MaterialTheme.typography.titleLarge) }
                                items(favorites) { song -> SongRow(song,{play(song)},{setFavorite(song, false)},"移除",{ playlistSong = song },{ download(song) },{ play(song, enqueue = true) }) }
                                item { Text("最近播放", style = MaterialTheme.typography.titleLarge) }
                                items(history) { song -> SongRow(song,{play(song)},{setFavorite(song, true)},addToPlaylist = { playlistSong = song },download = { download(song) }) }
                            } else {
                                item {
                                    TextButton(onClick = { selectedPlaylist = null }) { Text("返回资料库") }
                                    Text(playlist.name, style = MaterialTheme.typography.titleLarge)
                                    Row {
                                        TextButton(onClick = {
                                            renamingPlaylist = playlist.id
                                            playlistName = playlist.name
                                            nameDialog = true
                                        }) { Text("重命名") }
                                        TextButton(onClick = { deletingPlaylist = playlist }) { Text("删除歌单") }
                                    }
                                }
                                items(playlist.songs) { song ->
                                    SongRow(song, { play(song) }, {
                                        updatePlaylists { playlistStore.removeSong(playlist.id, song) }
                                    }, "移出", enqueue = { play(song, enqueue = true) })
                                }
                            }
                        }
                    }
                    2 -> {
                        Text("插件管理",style=MaterialTheme.typography.titleLarge)
                        registry.loadFailures.forEach { (id, message) ->
                            Text("$id：$message", color=MaterialTheme.colorScheme.error)
                        }
                        Row {
                            TextButton(enabled = !registration.checking && !busy, onClick = { registrationRevision++ }) { Text("重新检测音源") }
                            TextButton(enabled = !registration.checking, onClick = {
                                val report = buildString {
                                    appendLine("YCoda 插件诊断")
                                    appendLine("Android API: " + android.os.Build.VERSION.SDK_INT)
                                    appendLine("已安装: " + installed.size + "；已注册: " + sources.size)
                                    installed.forEach { item ->
                                        appendLine(item.plugin.id + " v" + item.plugin.manifest.optString("version") + " enabled=" + item.enabled)
                                        sources.filter { it.plugin.id == item.plugin.id }.forEach { source ->
                                            appendLine("  " + source.id + ": " + source.capabilities.sorted().joinToString())
                                            appendLine("  foreignSongs=" + (source.value("playback.audio@1", "foreignSongs") == true))
                                        }
                                        registration.failures[item.plugin.id]?.let { detail ->
                                            // Redact common URL/credential shapes before copying diagnostics.
                                            val redacted = detail.replace(Regex("https?://[^\\s]+", RegexOption.IGNORE_CASE), "[URL]")
                                                .replace(Regex("(token|cookie|authorization|password|secret|api[_-]?key)\\s*[:=]\\s*[^\\s,;]+", RegexOption.IGNORE_CASE), "$1=[已隐藏]")
                                            appendLine("  初始化失败：" + redacted.take(300))
                                        }
                                    }
                                    appendLine("运行记录（不含请求地址、参数或账号）：")
                                    append(PluginDiagnostics.report())
                                }
                                val clipboard = getSystemService(android.content.ClipboardManager::class.java)
                                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("YCoda 插件诊断", report))
                                android.widget.Toast.makeText(this@MainActivity, "诊断已复制", android.widget.Toast.LENGTH_SHORT).show()
                            }) { Text("复制诊断") }
                        }
                        Button(enabled=!busy,onClick={pending=registry.sample()}){Text("启用 iTunes 试听示例")}
                        OutlinedButton(enabled=!busy,onClick={importer.launch(arrayOf("*/*"))}){Text("导入 .codaplugin")}
                        OutlinedButton(enabled=!busy,onClick={lxImporter.launch(arrayOf("*/*"))}){Text("导入洛雪 .js 音源")}
                        OutlinedButton(enabled=!busy,onClick={catalogDialog=true}){Text("添加 Coda 插件源")}
                        Text("使用 QuickJS 运行插件，并验证插件提供的作者签名。部分插件接口仍在移植。")
                        Text("AGPL-3.0-or-later · Coda Android 移植")
                        LazyColumn {
                            catalogs.forEachIndexed { index, catalog ->
                                item {
                                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                        Text(catalog.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                                        TextButton(enabled = !busy, onClick = { refreshCatalog(catalog) }) { Text("刷新") }
                                        TextButton(enabled = !busy, onClick = {
                                            scope.launch {
                                                try { catalogs = withContext(Dispatchers.IO) { catalogStore.remove(index) } }
                                                catch (cancelled: CancellationException) { throw cancelled }
                                                catch (failure: Exception) { error = failure.message ?: "无法移除插件源" }
                                            }
                                        }) { Text("移除") }
                                    }
                                }
                                items(catalog.entries) { entry ->
                                    val current = installed.firstOrNull { it.plugin.id == entry.id }
                                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                        Column(Modifier.weight(1f)) {
                                            Text(entry.name + " · " + entry.version)
                                            Text(entry.description, style = MaterialTheme.typography.labelSmall)
                                        }
                                        TextButton(enabled = !busy && pending == null && current?.plugin?.manifest?.optString("version") != entry.version,
                                            onClick = { installFromCatalog(entry) }) {
                                            Text(if (current == null) "安装" else if (current.plugin.manifest.optString("version") == entry.version) "已安装" else "更新")
                                        }
                                    }
                                }
                            }
                            item {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    Text("AutoMix", Modifier.weight(1f))
                                    Switch(autoMixEnabled, onCheckedChange = {
                                        autoMixEnabled = it
                                        autoMixPrefs.edit().putBoolean("enabled", it).apply()
                                    })
                                }
                                if (autoMixEnabled) {
                                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                        Text("离线歌曲节拍对齐", Modifier.weight(1f))
                                        Switch(beatAlignment, onCheckedChange = {
                                            beatAlignment = it
                                            autoMixPrefs.edit().putBoolean("beatAlignment", it).apply()
                                        })
                                    }
                                    Text("淡化时长 ${fadeSeconds} 秒")
                                    Slider(fadeSeconds.toFloat(), onValueChange = {
                                        fadeSeconds = it.toInt()
                                        autoMixPrefs.edit().putInt("seconds", fadeSeconds).apply()
                                    }, valueRange = 3f..20f, steps = 16)
                                }
                            }
                            item {
                                Text("资料库同步", style = MaterialTheme.typography.titleLarge)
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    TextButton(enabled=!syncing, onClick={ syncPicker.launch(syncFolder) }) { Text("选择共享目录") }
                                    TextButton(enabled=!syncing && syncFolder != null,onClick=::synchronizeLibrary) { Text("立即同步") }
                                }
                                if (syncMessage.isNotBlank()) Text(syncMessage)
                            }
                            items(installed, key = { it.plugin.id }) { item ->
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        val actual = sources.filter { it.plugin.id == item.plugin.id }
                                        Text(actual.joinToString { it.name }.ifBlank { item.plugin.id })
                                        Text(when {
                                            !item.enabled -> "已停用"
                                            registration.checking -> "正在初始化"
                                            actual.isEmpty() -> "未注册音源"
                                            else -> actual.joinToString("；") { source ->
                                                source.name + "：" + listOfNotNull(
                                                    "搜索".takeIf { source.supports("search@1", "searchSongs") },
                                                    "发现".takeIf { source.capabilities.any { it in setOf("recommendations@1", "explore@1", "coda.charts@1", "coda.home@1") } },
                                                    "播放".takeIf { source.supports("playback.audio@1", "getAudioSource") },
                                                    "歌词".takeIf { source.supports("lyrics@1", "getLyrics") }
                                                ).joinToString(" / ").ifBlank { "其他能力" }
                                            }
                                        }, style=MaterialTheme.typography.labelSmall)
                                        registration.failures[item.plugin.id]?.let { Text(it, color=MaterialTheme.colorScheme.error, style=MaterialTheme.typography.labelSmall) }
                                    }
                                    if (registry.canExport(item.plugin.id)) {
                                        TextButton(enabled = !busy && exportPluginId == null, onClick = {
                                            exportPluginId = item.plugin.id
                                            val version = item.plugin.manifest.optString("version", "1")
                                                .replace(Regex("[^a-zA-Z0-9._-]"), "_").take(40)
                                            try {
                                                exporter.launch("${item.plugin.id}-$version.codaplugin")
                                            } catch (failure: Exception) {
                                                exportPluginId = null
                                                error = "无法打开保存对话框：" + (failure.message ?: failure.javaClass.simpleName)
                                            }
                                        }) { Text("导出") }
                                    }
                                    TextButton(enabled=!busy,onClick={
                                        changePlugins { registry.setEnabled(item.plugin.id, !item.enabled) }
                                    }) { Text(if (item.enabled) "停用插件" else "启用插件") }
                                }
                            }
                            items(sources.filter { "auth@1" in it.capabilities }) { source ->
                                TextButton(enabled=!busy,onClick={ accountSource = source }) { Text("${source.id} 账号") }
                            }
                            items(sources.filter {
                                "coda.cloud@1" in it.capabilities && it.plugin.allowed("files.pick") && it.plugin.allowed("net")
                            }) { source ->
                                TextButton(enabled=!busy,onClick={
                                    cloudUploadSource = source
                                    cloudPicker.launch(arrayOf("audio/*"))
                                }) { Text("上传音频到 ${source.id} 云盘") }
                            }
                        }
                    }
                    3 -> {
                        val cover = currentSong?.optString("coverUrl")
                        val themeColor = MaterialTheme.colorScheme.primary
                        var coverColor by remember(cover, themeColor) { mutableStateOf(themeColor) }
                        val glow by animateColorAsState(coverColor, tween(700), label = "cover glow")
                        val phase = if (playing) {
                            val transition = rememberInfiniteTransition(label = "cover movement")
                            transition.animateFloat(0.2f, 0.8f,
                                infiniteRepeatable(tween(7_000), RepeatMode.Reverse), label = "cover position").value
                        } else 0.5f
                        Column(Modifier.fillMaxSize().drawBehind {
                            if (cover.isNullOrBlank() || size.minDimension <= 0) return@drawBehind
                            drawRect(Brush.radialGradient(
                                listOf(glow.copy(alpha = 0.22f), Color.Transparent),
                                center = Offset(size.width * phase, size.height * 0.23f),
                                radius = size.maxDimension * 0.75f
                            ))
                        }) {
                            if (!cover.isNullOrBlank()) AsyncImage(
                                model = cover, contentDescription = "封面",
                                modifier = Modifier.fillMaxWidth().height(220.dp),
                                onSuccess = { image ->
                                    runCatching {
                                        val bitmap = image.result.drawable.toBitmap(12, 12)
                                        val colors = IntArray(144)
                                        bitmap.getPixels(colors, 0, 12, 0, 0, 12, 12)
                                        val visible = colors.filter { android.graphics.Color.alpha(it) > 127 }
                                        if (visible.isNotEmpty()) coverColor = Color(
                                            visible.map(android.graphics.Color::red).average().toInt(),
                                            visible.map(android.graphics.Color::green).average().toInt(),
                                            visible.map(android.graphics.Color::blue).average().toInt()
                                        )
                                    }
                                }
                            )
                            Text(title.ifBlank{"未播放"},style=MaterialTheme.typography.headlineSmall)
                            Slider(value=if(duration>0)position.toFloat().coerceIn(0f,duration.toFloat()) else 0f,onValueChange={controller?.seekTo(it.toLong())},valueRange=0f..duration.coerceAtLeast(1).toFloat())
                            Text(format(position)+" / "+format(duration))
                            Row {
                                TextButton(onClick = { controller?.seekToPreviousMediaItem() }) { Text("上一首") }
                                Button(onClick={controller?.let{if(it.isPlaying)it.pause()else it.play()}}){Text(if(playing)"暂停" else "播放")}
                                TextButton(onClick = { controller?.seekToNextMediaItem() }) { Text("下一首") }
                            }
                            val activeLine = Lyrics.active(lyrics, position)
                            LazyColumn {
                                itemsIndexed(lyrics) { index, line ->
                                    LyricRow(line, position, index == activeLine) { controller?.seekTo(line.timeMs) }
                                }
                            }
                        }
                    }
                    4 -> DiscoveryScreen(this@MainActivity, sources) { song ->
                        SongRow(song, { play(song) }, { setFavorite(song, true) }, addToPlaylist = { playlistSong = song }, download = { download(song) }, enqueue = { play(song, enqueue = true) })
                    }
                }
            }
        }
    }
    @Composable private fun LyricRow(line: LyricLine, position: Long, active: Boolean, seek: () -> Unit) {
        val colors = MaterialTheme.colorScheme
        val text = buildAnnotatedString {
            when {
                !active -> append(line.text)
                line.words.isEmpty() -> withStyle(SpanStyle(color = colors.primary)) { append(line.text) }
                else -> line.words.forEach { word ->
                    val color = if (position >= word.startMs) colors.primary else colors.onSurfaceVariant
                    withStyle(SpanStyle(color = color)) { append(word.text) }
                }
            }
        }
        Column(Modifier.fillMaxWidth().clickable(onClick = seek).padding(8.dp)) {
            Text(text, color = colors.onSurface)
            line.translation?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant) }
            line.romanization?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant) }
        }
    }

    @Composable private fun SongRow(
        song: JSONObject, play: () -> Unit, favorite: () -> Unit, action: String = "收藏",
        addToPlaylist: (() -> Unit)? = null, download: (() -> Unit)? = null, enqueue: (() -> Unit)? = null
    ) {
        Row(Modifier.fillMaxWidth().clickable(onClick=play).padding(vertical=8.dp),verticalAlignment=Alignment.CenterVertically){
            AsyncImage(model=song.optString("coverUrl"),contentDescription=null,modifier=Modifier.size(52.dp))
            Column(Modifier.weight(1f).padding(horizontal=10.dp)){Text(song.optString("title"),maxLines=2);Text(artist(song),style=MaterialTheme.typography.bodySmall)}
            TextButton(onClick=favorite){Text(action)}
            if (addToPlaylist != null || download != null || enqueue != null) {
                var menu by remember { mutableStateOf(false) }
                Box {
                    TextButton(onClick = { menu = true }) { Text("更多") }
                    DropdownMenu(menu, onDismissRequest = { menu = false }) {
                        if (addToPlaylist != null) DropdownMenuItem(text = { Text("添加到歌单") }, onClick = { menu = false; addToPlaylist() })
                        if (download != null) DropdownMenuItem(text = { Text("下载") }, onClick = { menu = false; download() })
                        if (enqueue != null) DropdownMenuItem(text = { Text("加入待播") }, onClick = { menu = false; enqueue() })
                    }
                }
            }
        }
    }
    private fun artist(song: JSONObject): String = when(val a=song.opt("artists")) {
        is JSONArray -> (0 until a.length()).joinToString(" / "){i-> (a.opt(i) as? JSONObject)?.optString("name") ?: a.optString(i)}
        else -> a?.toString() ?: ""
    }
    private fun sameSong(first: JSONObject, second: JSONObject): Boolean {
        val (firstPlugin, firstSource, firstId, firstKind) = songIdentity(first)
        val (secondPlugin, secondSource, secondId, secondKind) = songIdentity(second)
        return firstId == secondId && firstKind == secondKind &&
            (firstSource == secondSource || firstSource.isEmpty() || secondSource.isEmpty()) &&
            (firstPlugin == secondPlugin || firstPlugin.isEmpty() || secondPlugin.isEmpty())
    }
    private fun readList(raw: String): List<JSONObject> = runCatching { JSONArray(raw).let { a -> List(a.length()) { a.getJSONObject(it) } } }.getOrDefault(emptyList())
    private fun format(ms:Long) = "%d:%02d".format(ms/60000,ms/1000%60)
}
