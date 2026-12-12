package com.yagay.ycoda

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject

internal data class PluginSource(val plugin: PluginPackage, val id: String, val capabilities: Set<String>) {
    companion object {
        fun enabled(installed: List<PluginRegistry.Installed>): List<PluginSource> =
            installed.filter { it.enabled }.flatMap { (plugin) ->
                val sources = plugin.manifest.getJSONArray("sources")
                List(sources.length()) { index ->
                    val source = sources.getJSONObject(index)
                    val requires = source.optJSONArray("requires") ?: JSONArray()
                    PluginSource(plugin, source.getString("id"), (0 until requires.length()).map(requires::getString).toSet())
                }
            }
    }

    fun identify(song: JSONObject): JSONObject =
        song.put("_ycodaPlugin", plugin.id).put("_ycodaSource", id)
}

internal suspend fun searchPlugins(context: Context, sources: List<PluginSource>, query: String): SearchResult =
    coroutineScope {
        val gate = Semaphore(4)
        val responses = sources.filter { "search@1" in it.capabilities }.map { source ->
            async {
                gate.withPermit {
                    try {
                        val response = PluginHost(context, source.plugin)
                            .invoke("search@1", "searchSongs", JSONArray().put(query).put(40).put(0), source.id) as JSONObject
                        val songs = response.getJSONArray("items")
                        SearchResult(List(songs.length()) { source.identify(songs.getJSONObject(it)) }, 0)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        SearchResult(emptyList(), 1)
                    }
                }
            }
        }.awaitAll()
        SearchResult(responses.flatMap { it.songs }.distinctBy(::songIdentity), responses.sumOf { it.failed })
    }

internal data class SearchResult(val songs: List<JSONObject>, val failed: Int)

internal fun songIdentity(song: JSONObject): List<String> =
    listOf(song.optString("_ycodaPlugin"), song.optString("_ycodaSource", song.optString("source")),
        song.optString("id"), song.optString("kind", "song"))
