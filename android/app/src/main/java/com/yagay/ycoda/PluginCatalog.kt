package com.yagay.ycoda

import android.content.Context
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

internal data class PluginCatalog(val name: String, val entries: List<Entry>, val raw: String) {
    data class Entry(val id: String, val name: String, val version: String, val description: String,
        val url: String, val sha256: String)

    companion object {
        private const val INDEX_LIMIT = 1024 * 1024
        private const val PACKAGE_LIMIT = 32 * 1024 * 1024
        private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .callTimeout(60, TimeUnit.SECONDS).build()

        fun read(input: InputStream): PluginCatalog = parse(bounded(input, INDEX_LIMIT).decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF"))

        fun parse(raw: String): PluginCatalog {
            require(raw.length <= INDEX_LIMIT) { "插件源过大" }
            val root = JSONObject(raw)
            val plugins = root.getJSONArray("plugins")
            require(plugins.length() in 1..256) { "插件数量无效" }
            val entries = (0 until plugins.length()).map { i ->
                val item = plugins.getJSONObject(i)
                val id = item.getString("id")
                val hash = item.getString("sha256").lowercase(java.util.Locale.ROOT)
                val url = checkedUrl(item.getString("url")).toString()
                require(id.matches(Regex("[a-z0-9-]{1,64}"))) { "插件 ID 无效" }
                require(hash.matches(Regex("[a-f0-9]{64}"))) { "插件 SHA-256 无效" }
                val version = item.getString("version")
                require(version.isNotBlank() && version.length <= 100)
                Entry(id, item.optString("name", id).take(100), version, item.optString("description").take(1000), url, hash)
            }
            require(entries.map { it.id }.distinct().size == entries.size) { "插件源包含重复 ID" }
            return PluginCatalog(root.optString("name", "Coda 插件源").take(100), entries, raw)
        }

        fun fetch(url: String): PluginCatalog = read(get(url, INDEX_LIMIT).inputStream())

        fun refreshAddress(catalog: PluginCatalog): String? {
            val roots = catalog.entries.map { entry ->
                val raw = githubMirror(entry.url) ?: return null
                val parts = raw.toHttpUrl().pathSegments
                if (parts.size != 5 || parts[3] != "plugins") return null
                "https://raw.githubusercontent.com/" + parts.take(3).joinToString("/") + "/index.json"
            }.distinct()
            return roots.singleOrNull()
        }

        fun githubMirror(address: String): String? {
            val url = checkedUrl(address)
            if (url.host != "cdn.jsdelivr.net" || url.query != null || url.fragment != null) return null
            val parts = url.pathSegments
            if (parts.size < 4 || parts[0] != "gh") return null
            val repoRef = parts[2].split('@')
            if (repoRef.size != 2 || (listOf(parts[1]) + repoRef + parts.drop(3)).any {
                    !it.matches(Regex("[a-zA-Z0-9._-]+")) || it == "." || it == ".."
                }) return null
            return "https://raw.githubusercontent.com/" + (listOf(parts[1]) + repoRef + parts.drop(3)).joinToString("/")
        }

        fun download(entry: Entry, registry: PluginRegistry): PluginRegistry.Candidate {
            val addresses = listOfNotNull(entry.url, githubMirror(entry.url)).distinct()
            val errors = mutableListOf<String>()
            var verified: ByteArray? = null
            for (address in addresses) {
                try {
                    val bytes = get(address, PACKAGE_LIMIT)
                    require(MessageDigest.getInstance("SHA-256").digest(bytes).toHexString() == entry.sha256) {
                        "SHA-256 不匹配，请刷新插件源"
                    }
                    verified = bytes
                    break
                } catch (failure: Exception) {
                    errors.add(checkedUrl(address).host + "：" + (failure.message ?: failure.javaClass.simpleName).take(200))
                }
            }
            val bytes = verified ?: error(errors.joinToString("\n"))
            val candidate = try { registry.inspect(bytes.inputStream()) }
                catch (failure: Exception) { error("插件包校验失败：" + (failure.message ?: failure.javaClass.simpleName)) }
            require(candidate.plugin.id == entry.id && candidate.plugin.manifest.optString("version") == entry.version) { "插件 ID 或版本与索引不一致" }
            return candidate
        }

        private fun checkedUrl(value: String): okhttp3.HttpUrl {
            val url = value.toHttpUrl()
            require(url.isHttps && url.port == 443 && url.username.isEmpty() && url.password.isEmpty()) { "仅允许 HTTPS 插件源地址" }
            return url
        }

        private fun get(address: String, limit: Int): ByteArray {
            var url = checkedUrl(address)
            repeat(5) {
                client.newCall(Request.Builder().url(url).build()).execute().use { response ->
                    if (response.code in setOf(301, 302, 303, 307, 308)) {
                        url = checkedUrl(checkNotNull(url.resolve(checkNotNull(response.header("Location")))).toString())
                    } else {
                        require(response.isSuccessful) { "HTTP " + response.code }
                        val body = checkNotNull(response.body)
                        require(body.contentLength() <= limit) { "文件超过大小限制" }
                        return body.byteStream().use { bounded(it, limit) }
                    }
                }
            }
            error("重定向次数超过限制")
        }

        private fun bounded(input: InputStream, limit: Int): ByteArray {
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                require(output.size() + n <= limit) { "文件超过大小限制" }
                output.write(buffer, 0, n)
            }
            return output.toByteArray()
        }
    }
}

internal class PluginCatalogStore(context: Context) {
    private val prefs = context.getSharedPreferences("plugin-catalogs", Context.MODE_PRIVATE)
    @Synchronized fun load(): List<PluginCatalog> {
        val array = JSONArray(prefs.getString("indexes", "[]") ?: "[]")
        return (0 until array.length()).mapNotNull { runCatching { PluginCatalog.parse(array.getString(it)) }.getOrNull() }
    }
    @Synchronized fun add(catalog: PluginCatalog): List<PluginCatalog> {
        val items = load().filterNot { it.name == catalog.name } + catalog
        require(items.size <= 16) { "最多保存 16 个插件源" }
        save(items)
        return items
    }
    @Synchronized fun remove(index: Int): List<PluginCatalog> {
        val items = load().filterIndexed { i, _ -> i != index }
        save(items)
        return items
    }
    private fun save(items: List<PluginCatalog>) {
        check(prefs.edit().putString("indexes", JSONArray(items.map { it.raw }).toString()).commit())
    }
}
