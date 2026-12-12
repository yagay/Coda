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

internal data class PluginSource(
    val plugin: PluginPackage, val id: String, val capabilities: Set<String>,
    val registration: JSONObject? = null
) {
    val name: String get() {
        val source = plugin.manifest.getJSONArray("sources").let { sources ->
            (0 until sources.length()).map(sources::getJSONObject).firstOrNull { it.optString("id") == id }
        }
        fun label(value: Any?): String? = when (value) {
            is String -> value.takeIf { it.isNotBlank() }
            is JSONObject -> {
                val language = java.util.Locale.getDefault().toLanguageTag()
                listOf(language, language.substringBefore('-'), "zh-Hans", "en")
                    .firstNotNullOfOrNull { value.optString(it).takeIf(String::isNotBlank) }
                    ?: value.keys().asSequence().map { value.optString(it) }.firstOrNull(String::isNotBlank)
            }
            else -> null
        }
        return label(source?.opt("name")) ?: label(plugin.manifest.opt("name")) ?: id
    }

    fun supports(capability: String, member: String): Boolean {
        if (capability !in capabilities) return false
        val actual = registration ?: return true
        val members = actual.optJSONObject("capabilities")?.optJSONObject(capability)?.optJSONArray("members")
            ?: return false
        return (0 until members.length()).any { members.optString(it) == member }
    }

    fun value(capability: String, key: String): Any? =
        registration?.optJSONObject("capabilities")?.optJSONObject(capability)?.optJSONObject("values")?.opt(key)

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

internal data class SourceRegistrationResult(
    val sources: List<PluginSource> = emptyList(),
    val failures: Map<String, String> = emptyMap(),
    val checking: Boolean = false
)

internal suspend fun registerPlugins(context: Context, installed: List<PluginRegistry.Installed>): SourceRegistrationResult =
    coroutineScope {
        val gate = Semaphore(2)
        val results = installed.filter { it.enabled }.map { entry ->
            async {
                gate.withPermit {
                    try {
                        val registered = PluginHost(context, entry.plugin).registrations()
                        val declared = PluginSource.enabled(listOf(entry))
                        val sources = declared.mapNotNull { source ->
                            val registration = registered.optJSONObject(source.id) ?: return@mapNotNull null
                            val capabilities = registration.optJSONObject("capabilities") ?: return@mapNotNull null
                            source.copy(capabilities = capabilities.keys().asSequence().toSet(), registration = registration)
                        }
                        val missing = declared.map { it.id }.filterNot { id -> sources.any { it.id == id } }
                        val failures = if (missing.isEmpty()) emptyMap() else
                            mapOf(entry.plugin.id to ("未注册音源：" + missing.joinToString()))
                        SourceRegistrationResult(sources, failures)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        SourceRegistrationResult(failures = mapOf(entry.plugin.id to
                            (failure.message ?: "插件初始化失败").take(300)))
                    }
                }
            }
        }.awaitAll()
        SourceRegistrationResult(results.flatMap { it.sources }, results.flatMap { it.failures.entries }.associate { it.key to it.value })
    }

internal suspend fun searchPlugins(context: Context, sources: List<PluginSource>, query: String): SearchResult =
    coroutineScope {
        val gate = Semaphore(4)
        val responses = sources.filter { it.supports("search@1", "searchSongs") }.map { source ->
            async {
                gate.withPermit {
                    try {
                        val response = PluginHost(context, source.plugin)
                            .invoke("search@1", "searchSongs", JSONArray().put(query).put(40).put(0), source.id) as JSONObject
                        val songs = response.getJSONArray("items")
                        SearchResult(List(songs.length()) { source.identify(songs.getJSONObject(it)) }, 0)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        SearchResult(emptyList(), 1, listOf(source.name + "：" + (failure.message ?: "搜索失败").take(180)))
                    }
                }
            }
        }.awaitAll()
        SearchResult(responses.flatMap { it.songs }.distinctBy(::songIdentity), responses.sumOf { it.failed }, responses.flatMap { it.errors })
    }

internal data class SearchResult(val songs: List<JSONObject>, val failed: Int, val errors: List<String> = emptyList())

internal fun songIdentity(song: JSONObject): List<String> =
    listOf(song.optString("_ycodaPlugin"), song.optString("_ycodaSource", song.optString("source")),
        song.optString("id"), song.optString("kind", "song"))
