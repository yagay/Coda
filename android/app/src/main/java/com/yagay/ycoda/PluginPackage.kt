package com.yagay.ycoda

import android.content.Context
import org.json.JSONObject
import java.io.InputStream
import java.util.zip.ZipInputStream

data class PluginPackage(val manifest: JSONObject, val script: String, val strings: JSONObject) {
    val id: String get() = manifest.getString("id")
    val source: String get() = manifest.getJSONArray("sources").getJSONObject(0).getString("id")
    val hosts: List<String> get() = manifest.optJSONArray("hosts")?.let { a -> List(a.length()) { a.getString(it) } } ?: emptyList()
    fun allowed(permission: String): Boolean = manifest.optJSONArray("permissions")?.let { a -> (0 until a.length()).any { a.getString(it) == permission } } ?: false
    fun check() {
        require(manifest.getInt("coda") == 1)
        require(id.matches(Regex("[a-z0-9-]{1,64}")))
        require(manifest.getJSONArray("sources").length() == 1) { "This host currently supports one source per plugin" }
        require(source.matches(Regex("[a-z0-9._-]{1,64}")))
        require(hosts.all { it.matches(Regex("(?:\\*\\.)?[a-zA-Z0-9.-]+")) }) { "Explicit HTTPS domains required" }
        require(script.length <= 2_000_000)
    }
    companion object {
        fun sample(context: Context): PluginPackage {
            fun asset(path: String) = context.assets.open("sample/" + path).bufferedReader().use { it.readText() }
            return PluginPackage(JSONObject(asset("plugin.json")), asset("index.js"), JSONObject(asset("locales/zh-Hans.json"))).also { it.check() }
        }
        fun read(input: InputStream): PluginPackage {
            val files = mutableMapOf<String, ByteArray>()
            var total = 0
            ZipInputStream(input).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    val name = entry.name
                    require(!name.startsWith("/") && !name.contains('\\') && name.split('/').none { it == ".." })
                    if (!entry.isDirectory) {
                        require(files.size < 128 && !files.containsKey(name))
                        val output = java.io.ByteArrayOutputStream()
                        val buf = ByteArray(8192)
                        while (true) {
                            val n = zip.read(buf)
                            if (n < 0) break
                            total += n
                            require(total <= 4_000_000) { "Plugin too large" }
                            output.write(buf, 0, n)
                        }
                        files[name] = output.toByteArray()
                    }
                    zip.closeEntry()
                }
            }
            require(!files.containsKey("coda.sig.json")) { "Signed packages not supported until signature verification is implemented" }
            val manifest = JSONObject(files.getValue("plugin.json").decodeToString())
            val main = manifest.getString("main")
            require(main.endsWith(".js"))
            val locale = manifest.optString("locales", "locales") + "/zh-Hans.json"
            return PluginPackage(manifest, files.getValue(main).decodeToString(),
                files[locale]?.let { JSONObject(it.decodeToString()) } ?: JSONObject()).also { it.check() }
        }
    }
}
