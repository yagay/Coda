package com.yagay.ycoda

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

private data class Shelf(val id: String, val title: String)
private data class Feed(val songs: List<JSONObject>, val charts: List<JSONObject>, val shelves: List<Shelf>,
    val playlists: List<JSONObject> = emptyList(), val errors: List<String> = emptyList())
private data class Listing(val title: String, val songs: List<JSONObject> = emptyList(), val playlists: List<JSONObject> = emptyList())

@Composable
internal fun DiscoveryScreen(
    context: Context,
    sources: List<PluginSource>,
    songRow: @Composable (JSONObject) -> Unit
) {
    val eligible = sources.filter { source -> source.capabilities.any(discoveryCapabilities::contains) }
    var selected by remember { mutableStateOf<PluginSource?>(null) }
    val source = selected?.takeIf(eligible::contains) ?: eligible.firstOrNull()
    val scope = rememberCoroutineScope()
    var menu by remember { mutableStateOf(false) }
    var loading by remember(source) { mutableStateOf(false) }
    var error by remember(source) { mutableStateOf("") }
    var feed by remember(source) { mutableStateOf<Feed?>(null) }
    var listings by remember(source) { mutableStateOf(emptyList<Listing>()) }
    var refresh by remember(source) { mutableIntStateOf(0) }
    val listing = listings.lastOrNull()

    LaunchedEffect(source, refresh) {
        if (source == null) return@LaunchedEffect
        loading = true
        error = ""
        try {
            feed = discover(context, source)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            error = failure.message ?: "发现页加载失败"
        } finally {
            loading = false
        }
    }

    fun open(load: suspend () -> Listing) {
        if (loading) return
        loading = true
        scope.launch {
            try {
                listings = listings + load()
                error = ""
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                error = failure.message ?: "无法加载列表"
            } finally {
                loading = false
            }
        }
    }

    if (source == null) {
        Text("请启用支持推荐、探索或排行榜的音源")
        return
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) {
            TextButton(enabled = !loading, onClick = { menu = true }) { Text(source.name) }
            DropdownMenu(menu, onDismissRequest = { menu = false }) {
                eligible.forEach { choice ->
                    DropdownMenuItem(text = { Text("${choice.name} · ${choice.plugin.id}") }, onClick = {
                        selected = choice
                        menu = false
                    })
                }
            }
        }
        if (listing == null) TextButton(enabled = !loading, onClick = { refresh++ }) { Text("刷新") }
        else TextButton(enabled = !loading, onClick = { listings = listings.dropLast(1) }) { Text("返回") }
    }
    if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
    LazyColumn {
        if (listing == null) {
            val current = feed ?: return@LazyColumn
            if (current.errors.isNotEmpty()) item { Text(current.errors.joinToString("\n"), color = MaterialTheme.colorScheme.error) }
            if (current.songs.isEmpty() && current.charts.isEmpty() && current.shelves.isEmpty() && current.playlists.isEmpty()) {
                item { Text("当前音源未返回发现内容") }
            }
            if (current.shelves.isNotEmpty()) item { Text("探索", style = MaterialTheme.typography.titleLarge) }
            items(current.shelves) { shelf ->
                TextButton(enabled = !loading, onClick = { open { loadShelf(context, source, shelf) } }) { Text(shelf.title) }
            }
            if (current.charts.isNotEmpty()) item { Text("排行榜", style = MaterialTheme.typography.titleLarge) }
            items(current.charts) { chart ->
                TextButton(enabled = !loading, onClick = { open { loadPlaylist(context, source, chart, true) } }) {
                    Text(chart.optString("title", chart.optString("id")))
                }
            }
            if (current.playlists.isNotEmpty()) item { Text("推荐歌单", style = MaterialTheme.typography.titleLarge) }
            items(current.playlists) { playlist ->
                TextButton(enabled = !loading, onClick = { open { loadPlaylist(context, source, playlist, false) } }) {
                    Text(playlist.optString("title", playlist.optString("id")))
                }
            }
            if (current.songs.isNotEmpty()) item { Text("推荐歌曲", style = MaterialTheme.typography.titleLarge) }
            items(current.songs) { songRow(it) }
        } else {
            item { Text(listing.title, style = MaterialTheme.typography.titleLarge) }
            items(listing.playlists) { playlist ->
                TextButton(enabled = !loading, onClick = { open { loadPlaylist(context, source, playlist, false) } }) {
                    Text(playlist.optString("title", playlist.optString("id")))
                }
            }
            items(listing.songs) { songRow(it) }
            if (listing.playlists.isEmpty() && listing.songs.isEmpty()) item { Text("列表为空") }
        }
    }
}

private suspend fun discover(context: Context, source: PluginSource): Feed {
    val host = PluginHost(context, source.plugin)
    val errors = mutableListOf<String>()
    suspend fun call(capability: String, member: String, args: JSONArray = JSONArray()): Any? {
        if (!source.supports(capability, member)) return null
        return try { host.invoke(capability, member, args, source.id) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) {
            errors.add(member + "：" + (failure.message ?: "加载失败").take(180))
            null
        }
    }
    val songs = mutableListOf<JSONObject>()
    val playlists = mutableListOf<JSONObject>()
    val blocks = objects(source.value("coda.home@1", "blocks") as? JSONArray)
    val home = call("coda.home@1", "getHomeFeed", JSONArray().put(false)) as? JSONObject
    if (home != null) for (block in blocks) {
        val items = objects(home.optJSONArray(block.optString("slot")))
        when (block.optString("layout")) {
            "songs" -> songs.addAll(items)
            "playlists" -> playlists.addAll(items)
        }
    }
    if (songs.isEmpty()) songs.addAll(objects(call("recommendations@1", "getRecommendedSongs") as? JSONArray))
    if (songs.isEmpty()) songs.addAll(objects(call("recommendations@1", "getDailySongs") as? JSONArray))
    if (songs.isEmpty()) songs.addAll(objects(call("coda.home@1", "getHomeSongs", JSONArray().put(0)) as? JSONArray))
    if (playlists.isEmpty()) playlists.addAll(objects(call("recommendations@1", "getRecommendedCollections", JSONArray().put(30)) as? JSONArray))
    val charts = objects(call("coda.charts@1", "getToplists") as? JSONArray)
    val shelves = (call("explore@1", "getShelves") as? JSONArray ?: source.value("explore@1", "shelves") as? JSONArray)
    return Feed(songs.map(source::identify).distinctBy(::songIdentity), charts,
        objects(shelves).mapNotNull { entry ->
            val id = entry.optString("id")
            id.takeIf(String::isNotBlank)?.let { Shelf(id, entry.optString("title", id)) }
        }, playlists.distinctBy { it.optString("id") }, errors)
}

private suspend fun loadShelf(context: Context, source: PluginSource, shelf: Shelf): Listing {
    val result = PluginHost(context, source.plugin).invoke(
        "explore@1", "getSectionItems", JSONArray().put(shelf.id).put(0).put(40), source.id
    ) as JSONObject
    return Listing(shelf.title, playlists = objects(result.optJSONArray("items")))
}

private suspend fun loadPlaylist(context: Context, source: PluginSource, playlist: JSONObject, chart: Boolean): Listing {
    val host = PluginHost(context, source.plugin)
    val args = JSONArray().put(playlist)
    val preview = if (chart) optionalArray(host, source, "coda.charts@1", "getToplistPreview", args) else emptyList()
    val songs = if (preview.isNotEmpty()) preview.map { it.optJSONObject("song") ?: it } else {
        val result = host.invoke("catalog@1", "getPlaylistDetail", args, source.id) as JSONObject
        objects(result.optJSONArray("songs"))
    }
    return Listing(playlist.optString("title", playlist.optString("id")), songs.map(source::identify))
}

private suspend fun optionalArray(
    host: PluginHost,
    source: PluginSource,
    capability: String,
    member: String,
    args: JSONArray = JSONArray()
): List<JSONObject> {
    if (!source.supports(capability, member)) return emptyList()
    return try {
        objects(host.invoke(capability, member, args, source.id) as? JSONArray)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        emptyList()
    }
}

private fun objects(array: JSONArray?): List<JSONObject> =
    if (array == null) emptyList() else (0 until array.length()).mapNotNull(array::optJSONObject)

private val discoveryCapabilities = setOf("recommendations@1", "explore@1", "coda.charts@1", "coda.home@1")
