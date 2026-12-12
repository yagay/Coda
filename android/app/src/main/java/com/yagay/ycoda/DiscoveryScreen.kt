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
private data class Feed(val songs: List<JSONObject>, val charts: List<JSONObject>, val shelves: List<Shelf>)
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
            TextButton(enabled = !loading, onClick = { menu = true }) { Text(source.id) }
            DropdownMenu(menu, onDismissRequest = { menu = false }) {
                eligible.forEach { choice ->
                    DropdownMenuItem(text = { Text("${choice.id} · ${choice.plugin.id}") }, onClick = {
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
            if (current.songs.isEmpty() && current.charts.isEmpty() && current.shelves.isEmpty()) {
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

private suspend fun discover(context: Context, source: PluginSource): Feed = coroutineScope {
    val host = PluginHost(context, source.plugin)
    val songs = async {
        val recommended = optionalArray(host, source, "recommendations@1", "getRecommendedSongs")
        val daily = if (recommended.isEmpty()) optionalArray(host, source, "recommendations@1", "getDailySongs") else recommended
        val home = if (daily.isEmpty()) optionalArray(host, source, "coda.home@1", "getHomeSongs", JSONArray().put(0)) else daily
        home.map(source::identify)
    }
    val charts = async { optionalArray(host, source, "coda.charts@1", "getToplists") }
    val shelves = async {
        optionalArray(host, source, "explore@1", "getShelves").mapNotNull { entry ->
            val id = entry.optString("id")
            id.takeIf(String::isNotBlank)?.let { Shelf(id, entry.optString("title", id)) }
        }
    }
    Feed(songs.await(), charts.await(), shelves.await())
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
    if (capability !in source.capabilities) return emptyList()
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
