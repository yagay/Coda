package com.yagay.ycoda

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

internal object LxSource {
    fun read(input: InputStream): String {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            require(output.size() + count <= 1_500_000) { "洛雪脚本超过大小限制" }
            output.write(buffer, 0, count)
        }
        return output.toByteArray().decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")
    }

    fun archive(context: Context, script: String, hosts: String): ByteArray {
        require(script.length in 1..900_000) { "洛雪脚本超过大小限制" }
        val metadata = script.lineSequence().take(64).mapNotNull { header.find(it) }
            .associate { it.groupValues[1] to it.groupValues[2].trim() }
        val id = "lx-" + MessageDigest.getInstance("SHA-256").digest(script.encodeToByteArray()).toHexString().take(24)
        val name = metadata["name"]?.take(80)?.takeIf { it.isNotBlank() } ?: id
        val version = metadata["version"]?.take(40) ?: "1.0.0"
        val allowed = hosts.split(Regex("[,，\\s]+")).map { it.lowercase(Locale.ROOT) }.filter(String::isNotBlank).distinct()
        require(allowed.size <= 64) { "域名数量超过限制" }
        val manifest = JSONObject().put("coda", 1).put("id", id).put("main", "index.js").put("version", version)
            .put("name", name).put("lx", true).put("permissions", JSONArray(listOf("net"))).put("hosts", JSONArray(allowed))
            .put("sources", JSONArray().put(JSONObject().put("id", id).put("requires", JSONArray(listOf("playback.audio@1", "lyrics@1")))))
        val info = JSONObject(metadata).put("name", name).put("version", version).put("id", id)
        val adapter = context.assets.open("lx-source-adapter.js").bufferedReader().use { it.readText() }
        val entry = adapter + "\nmodule.exports.activate = coda => activateLxSource(coda, " +
            JSONObject.quote(script) + ", " + info.toString() + ");"
        val archive = ByteArrayOutputStream()
        ZipOutputStream(archive).use { zip ->
            for ((path, value) in mapOf("plugin.json" to manifest.toString(), "index.js" to entry)) {
                zip.putNextEntry(ZipEntry(path))
                zip.write(value.encodeToByteArray())
                zip.closeEntry()
            }
        }
        return archive.toByteArray()
    }

    /**
     * Older locally generated LX archives embedded the adapter at import time.
     * Reuse the current adapter only for unsigned LX wrappers whose source hash
     * matches their generated ID. Keep original archive bytes and permissions.
     */
    fun runtimeScript(context: Context, plugin: PluginPackage): String {
        if (!plugin.manifest.optBoolean("lx") || plugin.signerFingerprint != null) return plugin.script
        val marker = "\nmodule.exports.activate = coda => activateLxSource(coda, "
        val offset = plugin.script.lastIndexOf(marker)
        if (offset < 0 || !plugin.script.endsWith(");")) return plugin.script
        val args = runCatching {
            JSONArray("[" + plugin.script.substring(offset + marker.length, plugin.script.length - 2) + "]")
        }.getOrNull() ?: return plugin.script
        if (args.length() != 2 || args.opt(0) !is String || args.optJSONObject(1) == null) return plugin.script
        val raw = args.getString(0)
        val expected = "lx-" + MessageDigest.getInstance("SHA-256").digest(raw.encodeToByteArray()).toHexString().take(24)
        if (expected != plugin.id || args.getJSONObject(1).optString("id") != expected) return plugin.script
        val adapter = context.assets.open("lx-source-adapter.js").bufferedReader().use { it.readText() }
        return adapter + marker + JSONObject.quote(raw) + ", " + args.getJSONObject(1).toString() + ");"
    }

    fun track(song: JSONObject, source: String): JSONObject? =
        platform[source.lowercase(Locale.ROOT)]?.let { JSONObject(song.toString()).put("lxSource", it) }

    private val header = Regex("^\\s*\\*?\\s*@([a-zA-Z]+)\\s+(.*)$")
    private val platform = mapOf(
        "wy" to "wy", "netease" to "wy", "tx" to "tx", "qq" to "tx", "qqmusic" to "tx",
        "kg" to "kg", "kugou" to "kg", "kw" to "kw", "kuwo" to "kw", "mg" to "mg", "migu" to "mg"
    )
}
