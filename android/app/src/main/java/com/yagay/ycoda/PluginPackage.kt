package com.yagay.ycoda

import android.content.Context
import org.json.JSONObject
import java.io.InputStream
import java.util.zip.ZipInputStream

data class PluginPackage(
    val manifest: JSONObject,
    val script: String,
    val strings: JSONObject,
    val signerFingerprint: String? = null,
    val locales: JSONObject = JSONObject().put("zh-Hans", strings)
) {
    val id: String get() = manifest.getString("id")
    val source: String get() = manifest.getJSONArray("sources").getJSONObject(0).getString("id")
    val hosts: List<String> get() = manifest.optJSONArray("hosts")?.let { a -> List(a.length()) { a.getString(it) } } ?: emptyList()
    fun allowed(permission: String): Boolean = manifest.optJSONArray("permissions")?.let { a -> (0 until a.length()).any { a.getString(it) == permission } } ?: false
    fun check() {
        require(manifest.getInt("coda") == 1)
        require(id.matches(Regex("[a-z0-9-]{1,64}")))
        val sources = manifest.getJSONArray("sources")
        val ids = (0 until sources.length()).map { sources.getJSONObject(it).getString("id") }
        require(ids.isNotEmpty() && ids.distinct().size == ids.size && ids.all { it.matches(Regex("[a-z0-9._-]{1,64}")) })
        require(hosts.all { it.matches(Regex("(?:\\*\\.)?[a-zA-Z0-9.-]+")) }) { "Explicit HTTPS domains required" }
        require(script.length <= 2_000_000)
    }
    companion object {
        fun sample(context: Context): PluginPackage {
            fun asset(path: String) = context.assets.open("sample/" + path).bufferedReader().use { it.readText() }
            return PluginPackage(JSONObject(asset("plugin.json")), asset("index.js"), JSONObject(asset("locales/zh-Hans.json"))).also { it.check() }
        }
        fun read(input: InputStream): PluginPackage {
            val archive = mutableMapOf<String, ByteArray>()
            var total = 0
            var entries = 0
            ZipInputStream(input).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    require(++entries <= 4096)
                    val name = entry.name.removeSuffix("/")
                    require(safePath(name))
                    if (!entry.isDirectory) {
                        require(!archive.containsKey(name))
                        val output = java.io.ByteArrayOutputStream()
                        val buf = ByteArray(8192)
                        while (true) {
                            val n = zip.read(buf)
                            if (n < 0) break
                            total += n
                            require(total <= 64 * 1024 * 1024) { "插件解压后超过 64 MB" }
                            output.write(buf, 0, n)
                        }
                        if (!name.startsWith("__MACOSX/")) archive[name] = output.toByteArray()
                    } else {
                        require(zip.read() == -1) { "无效的插件目录记录" }
                    }
                    zip.closeEntry()
                }
            }
            val files = if ("plugin.json" in archive) archive else {
                val top = archive.keys.filter { '/' in it }.map { it.substringBefore('/') }.distinct().singleOrNull()
                require(top != null && "$top/plugin.json" in archive) { "插件包缺少 plugin.json" }
                archive.filterKeys { it.startsWith("$top/") }.mapKeys { it.key.substringAfter('/') }
            }
            val signer = files[PluginSignature.FILE]?.let { raw ->
                val signature = JSONObject(raw.decodeToString(throwOnInvalidSequence = true))
                requireNotNull(PluginSignature.verify(files, signature.getString("publicKey"), signature.getString("signature"))) {
                    "插件签名无效或文件已改动"
                }
            }
            val manifest = JSONObject(files.getValue("plugin.json").decodeToString())
            val main = manifest.getString("main")
            require(safePath(main) && main.endsWith(".js") && main.split('/').none { it.startsWith('.') })
            val localeDirectory = manifest.optString("locales", "locales")
            require(safePath(localeDirectory) && localeDirectory.split('/').none { it.startsWith('.') })
            val locales = JSONObject()
            files.forEach { (path, content) ->
                val locale = path.removePrefix("$localeDirectory/").removeSuffix(".json")
                if (path == "$localeDirectory/$locale.json" && locale.matches(Regex("[a-zA-Z0-9-]+"))) {
                    locales.put(locale, JSONObject(content.decodeToString()))
                }
            }
            return PluginPackage(manifest, files.getValue(main).decodeToString(throwOnInvalidSequence = true),
                locales.optJSONObject("zh-Hans") ?: JSONObject(), signer, locales).also { it.check() }
        }

        private fun safePath(path: String): Boolean = path.isNotBlank() &&
            path.none { it == '\\' || it == ':' || it.isISOControl() } &&
            path.split('/').none { it.isEmpty() || it == "." || it == ".." }
    }
}
