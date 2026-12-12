package com.yagay.ycoda

import android.content.ComponentName
import android.os.Bundle
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import coil.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

class MainActivity : ComponentActivity() {
    private var controller by mutableStateOf<MediaController?>(null)
    private lateinit var connection: com.google.common.util.concurrent.ListenableFuture<MediaController>
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        connection = MediaController.Builder(this, SessionToken(this, ComponentName(this, PlaybackService::class.java))).buildAsync()
        connection.addListener({ runCatching { controller = connection.get() } }, mainExecutor)
        setContent { MaterialTheme(colorScheme = if (androidx.compose.foundation.isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) { Screen() } }
    }
    override fun onDestroy() {
        MediaController.releaseFuture(connection)
        super.onDestroy()
    }
    @Composable private fun Screen() {
        val scope = rememberCoroutineScope()
        val prefs = remember { getSharedPreferences("library", MODE_PRIVATE) }
        val registry = remember { PluginRegistry(applicationContext) }
        var installed by remember { mutableStateOf(emptyList<PluginRegistry.Installed>()) }
        var pending by remember { mutableStateOf<PluginRegistry.Candidate?>(null) }
        val sources = remember(installed) { PluginSource.enabled(installed) }
        var query by remember { mutableStateOf("") }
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
        LaunchedEffect(registry) {
            runCatching { withContext(Dispatchers.IO) { registry.load() } }
                .onSuccess { installed = it }
                .onFailure { error = it.message ?: "无法读取已安装插件" }
        }
        val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) scope.launch {
                runCatching { withContext(Dispatchers.IO) { checkNotNull(contentResolver.openInputStream(uri)).use(registry::inspect) } }
                    .onSuccess { pending = it }.onFailure { error = it.message ?: "导入失败" }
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
            val remaining = favorites.filter { !sameSong(it, song) }
            favorites = if (selected) listOf(song) + remaining else remaining
            save("favorites", favorites)
        }
        fun performSearch() {
            if (sources.none { "search@1" in it.capabilities }) {
                error = "请先在设置启用支持搜索的插件"
                return
            }
            if (query.isBlank() || busy) return
            val keyword = query.trim()
            scope.launch {
                busy = true; error = ""
                try {
                    val result = searchPlugins(this@MainActivity, sources, keyword)
                    songs = result.songs
                    if (result.failed > 0) error = "${result.failed} 个音源搜索失败"
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) { error = e.message ?: "搜索失败" } finally { busy = false }
            }
        }
        fun play(song: JSONObject) {
            val pluginId = song.optString("_ycodaPlugin")
            val sourceId = song.optString("_ycodaSource", song.optString("source"))
            val trackSource = sources.firstOrNull { candidate ->
                candidate.id == sourceId && (pluginId.isEmpty() || candidate.plugin.id == pluginId)
            } ?: sources.singleOrNull()?.takeIf { pluginId.isEmpty() && sourceId.isEmpty() }
            if (trackSource == null) {
                error = "请先启用对应插件"
                return
            }
            val player = controller ?: run { error = "播放器尚未连接"; return }
            val host = PluginHost(this@MainActivity, trackSource.plugin)
            val pluginSong = JSONObject(song.toString()).apply { remove("_ycodaPlugin"); remove("_ycodaSource") }
            if (busy) return
            scope.launch {
                busy = true; error = ""
                try {
                    val source = host.invoke("playback.audio@1","getAudioSource",JSONArray().put(pluginSong).put("standard"), trackSource.id) as JSONObject
                    require(source.isNull("encryption")) { "不支持受保护的音频格式" }
                    val uri = Uri.parse(source.getString("url"))
                    require(uri.scheme == "https" && !uri.host.isNullOrBlank())
                    val metadata = MediaMetadata.Builder().setTitle(song.optString("title")).setArtist(artist(song))
                        .setArtworkUri(song.optString("coverUrl").takeIf { it.startsWith("https://") }?.let(Uri::parse)).build()
                    player.setMediaItem(MediaItem.Builder().setMediaId(trackSource.plugin.id + ":" + trackSource.id + ":" + song.optString("id")).setUri(uri).setMediaMetadata(metadata).build())
                    player.prepare(); player.play()
                    currentSong = song
                    history = (listOf(song) + history.filter { !sameSong(it, song) }).take(1000)
                    save("history", history)
                    lyrics = emptyList()
                    runCatching { host.invoke("lyrics@1","getLyrics",JSONArray().put(pluginSong), trackSource.id) as? JSONObject }
                        .getOrNull()?.let { result ->
                            val main = result.optJSONObject("main")
                            val format = main?.takeUnless { it.optBoolean("encrypted") }?.optString("format").orEmpty()
                            lyrics = Lyrics.parse(result.optString("lrc"), format, main?.optString("text").orEmpty())
                        }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) { error = e.message ?: "播放失败" } finally { busy = false }
            }
        }
        LaunchedEffect(controller) {
            while (true) {
                controller?.let { playing = it.isPlaying; title = it.mediaMetadata.title?.toString() ?: ""; position = it.currentPosition.coerceAtLeast(0); duration = it.duration.coerceAtLeast(0)
                    it.playerError?.let { e -> error = e.message ?: "播放错误" } }
                delay(if (tab == 3 && playing) 50 else 350)
            }
        }
        pending?.let { candidate ->
            val plugin = candidate.plugin
            AlertDialog(onDismissRequest={pending=null},title={Text("启用第三方插件？")},text={
                val signature = plugin.signerFingerprint?.let { "签名已验证\n签名者指纹：$it" } ?: "未提供作者签名"
                Text(plugin.id + "\n" + signature + "\n权限：" + (plugin.manifest.optJSONArray("permissions") ?: JSONArray()) +
                    "\n网络域名：" + plugin.hosts.joinToString() + "\n仅安装你信任的插件。")
            },
                confirmButton={TextButton(enabled=!busy,onClick={changePlugins { registry.install(candidate) }}){Text("启用")}},
                dismissButton={TextButton(onClick={pending=null}){Text("取消")}})
        }
        Scaffold(bottomBar={
            Column {
                if (title.isNotBlank()) Surface(tonalElevation=4.dp) {
                    Row(Modifier.fillMaxWidth().padding(12.dp),verticalAlignment=Alignment.CenterVertically) {
                        Text(title, Modifier.weight(1f).clickable { tab=3 },maxLines=1)
                        TextButton(onClick={controller?.let { if(it.isPlaying)it.pause()else it.play() }}) { Text(if(playing)"暂停" else "播放") }
                    }
                }
                NavigationBar { listOf("搜索","资料库","设置","播放").forEachIndexed { i, label ->
                    NavigationBarItem(selected=tab==i,onClick={tab=i},icon={Text(listOf("⌕","♫","⚙","▶")[i])},label={Text(label)})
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
                        Text(if (sources.isEmpty()) "未启用音乐插件" else "${sources.size} 个已启用音源",
                            style=MaterialTheme.typography.labelMedium)
                        LazyColumn { items(songs) { song -> SongRow(song,{play(song)},{setFavorite(song, true)}) } }
                    }
                    1 -> LazyColumn {
                        item { Text("收藏",style=MaterialTheme.typography.titleLarge) }
                        items(favorites) { song -> SongRow(song,{play(song)},{setFavorite(song, false)},"移除") }
                        item { Text("最近播放",style=MaterialTheme.typography.titleLarge) }
                        items(history) { song -> SongRow(song,{play(song)},{setFavorite(song, true)}) }
                    }
                    2 -> {
                        Text("插件管理",style=MaterialTheme.typography.titleLarge)
                        Button(enabled=!busy,onClick={pending=registry.sample()}){Text("启用 iTunes 试听示例")}
                        OutlinedButton(enabled=!busy,onClick={importer.launch(arrayOf("*/*"))}){Text("导入 .codaplugin")}
                        Text("使用 QuickJS 运行插件，并验证插件提供的作者签名。部分插件接口仍在移植。")
                        Text("AGPL-3.0-or-later · Coda Android 移植")
                        LazyColumn {
                            items(installed, key = { it.plugin.id }) { item ->
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    Text(item.plugin.id, Modifier.weight(1f))
                                    TextButton(enabled=!busy,onClick={
                                        changePlugins { registry.setEnabled(item.plugin.id, !item.enabled) }
                                    }) { Text(if (item.enabled) "停用插件" else "启用插件") }
                                }
                            }
                        }
                    }
                    3 -> {
                        currentSong?.let { AsyncImage(model=it.optString("coverUrl"),contentDescription="封面",modifier=Modifier.fillMaxWidth().height(220.dp)) }
                        Text(title.ifBlank{"未播放"},style=MaterialTheme.typography.headlineSmall)
                        Slider(value=if(duration>0)position.toFloat().coerceIn(0f,duration.toFloat()) else 0f,onValueChange={controller?.seekTo(it.toLong())},valueRange=0f..duration.coerceAtLeast(1).toFloat())
                        Text(format(position)+" / "+format(duration))
                        Button(onClick={controller?.let{if(it.isPlaying)it.pause()else it.play()}}){Text(if(playing)"暂停" else "播放")}
                        val activeLine = Lyrics.active(lyrics, position)
                        LazyColumn {
                            itemsIndexed(lyrics) { index, line ->
                                LyricRow(line, position, index == activeLine) { controller?.seekTo(line.timeMs) }
                            }
                        }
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
        Text(text, Modifier.fillMaxWidth().clickable(onClick = seek).padding(8.dp), color = colors.onSurface)
    }

    @Composable private fun SongRow(song:JSONObject,play:()->Unit,favorite:()->Unit,action:String="收藏") {
        Row(Modifier.fillMaxWidth().clickable(onClick=play).padding(vertical=8.dp),verticalAlignment=Alignment.CenterVertically){
            AsyncImage(model=song.optString("coverUrl"),contentDescription=null,modifier=Modifier.size(52.dp))
            Column(Modifier.weight(1f).padding(horizontal=10.dp)){Text(song.optString("title"),maxLines=2);Text(artist(song),style=MaterialTheme.typography.bodySmall)}
            TextButton(onClick=favorite){Text(action)}
        }
    }
    private fun artist(song: JSONObject): String = when(val a=song.opt("artists")) {
        is JSONArray -> (0 until a.length()).joinToString(" / "){i-> (a.opt(i) as? JSONObject)?.optString("name") ?: a.optString(i)}
        else -> a?.toString() ?: ""
    }
    private fun sameSong(first: JSONObject, second: JSONObject): Boolean {
        val (firstPlugin, firstSource, firstId) = songIdentity(first)
        val (secondPlugin, secondSource, secondId) = songIdentity(second)
        return firstId == secondId && (firstSource == secondSource || firstSource.isEmpty() || secondSource.isEmpty()) &&
            (firstPlugin == secondPlugin || firstPlugin.isEmpty() || secondPlugin.isEmpty())
    }
    private fun readList(raw: String): List<JSONObject> = runCatching { JSONArray(raw).let { a -> List(a.length()) { a.getJSONObject(it) } } }.getOrDefault(emptyList())
    private fun format(ms:Long) = "%d:%02d".format(ms/60000,ms/1000%60)
}
