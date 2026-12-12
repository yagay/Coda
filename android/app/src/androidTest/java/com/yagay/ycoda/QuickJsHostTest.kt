package com.yagay.ycoda

import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class QuickJsHostTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun packagedSampleActivatesAndReturnsLyrics() = runBlocking {
        val result = PluginHost(context, PluginPackage.sample(context))
            .invoke("lyrics@1", "getLyrics", JSONArray().put(JSONObject()))
        assertTrue(result is JSONObject)
    }

    @Test fun originalPreloadRunsTimersAndUtf8Codec() = runBlocking {
        val manifest = JSONObject("""{"id":"host-test","version":"1","permissions":["secrets"],"secrets":["token"],"sources":[{"id":"test","requires":["lyrics@1"]}]}""")
        val script = """
            module.exports.activate = coda => {
              coda.sources.register({id: "test", capabilities: {"lyrics@1": {
                async getLyrics() {
                  await new Promise(resolve => setTimeout(resolve, 10));
                  const bytes = new TextEncoder().encode("逐字🎵");
                  const url = new URL("preview?id=2", "https://example.com/music/");
                  const key = new Uint8Array(16);
                  const encrypted = coda.crypto.aes.encrypt(bytes, key);
                  coda.secrets.set("token", new TextDecoder().decode(coda.crypto.aes.decrypt(encrypted, key)));
                  const token = coda.secrets.get("token");
                  coda.secrets.remove("token");
                  return {lrc: token, url: url.href, removed: coda.secrets.get("token") === null};
                }
              }}});
            };
        """.trimIndent()
        val result = PluginHost(context, PluginPackage(manifest, script, JSONObject()))
            .invoke("lyrics@1", "getLyrics", JSONArray()) as JSONObject
        assertEquals("逐字🎵", result.getString("lrc"))
        assertEquals("https://example.com/music/preview?id=2", result.getString("url"))
        assertTrue(result.getBoolean("removed"))
    }

    @Test fun signedArchiveImportChecksEveryCoveredFile() {
        val manifest = """{"coda":1,"id":"signed-test","main":"index.js","sources":[{"id":"test","requires":["lyrics@1"]}]}"""
        val files = mapOf(
            "plugin.json" to manifest.encodeToByteArray(),
            "index.js" to "module.exports.activate = () => {};".encodeToByteArray(),
            "locales/en.json" to """{"some-key":"music"}""".encodeToByteArray()
        )
        val key = Ed25519PrivateKeyParameters(ByteArray(32) { it.toByte() }, 0)
        val message = PluginSignature.digest(files).encodeToByteArray()
        val signer = Ed25519Signer().apply {
            init(true, key)
            update(message, 0, message.size)
        }
        val encoder = Base64.getEncoder()
        val signature = JSONObject()
            .put("publicKey", encoder.encodeToString(key.generatePublicKey().encoded))
            .put("signature", encoder.encodeToString(signer.generateSignature()))
        val signed = files + (PluginSignature.FILE to signature.toString().encodeToByteArray())
        assertNotNull(PluginPackage.read(wrappedZip(signed).inputStream()).signerFingerprint)
        val tampered = signed + ("locales/en.json" to "{}".encodeToByteArray())
        val failure = runCatching { PluginPackage.read(wrappedZip(tampered).inputStream()) }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException && failure.message.orEmpty().contains("签名"))
    }

    @Test fun aggregatesSourcesWithoutCollapsingEqualIdsAcrossPlugins() = runBlocking {
        fun plugin(id: String, source: String): PluginRegistry.Installed {
            val manifest = JSONObject("""{"id":"$id","sources":[{"id":"$source","requires":["search@1"]}]}""")
            val script = """
                module.exports.activate = coda => coda.sources.register({
                  id: "$source", capabilities: {"search@1": {
                    async searchSongs(keyword) { return {items: [{id: "same", title: keyword}]}; }
                  }}
                });
            """.trimIndent()
            return PluginRegistry.Installed(PluginPackage(manifest, script, JSONObject()), true)
        }
        val result = searchPlugins(context, PluginSource.enabled(listOf(plugin("provider-one", "one"), plugin("provider-two", "two"))), "音乐")
        assertEquals(0, result.failed)
        assertEquals(listOf("provider-one", "provider-two"), result.songs.map { it.getString("_ycodaPlugin") })
        assertTrue(result.songs.all { it.getString("title") == "音乐" })
    }

    @Test fun enabledSampleSurvivesRegistryReload() {
        val registry = PluginRegistry(context)
        registry.install(registry.sample())
        val sample = registry.sample().plugin.id
        try {
            assertTrue(PluginRegistry(context).load().single { it.plugin.id == sample }.enabled)
            registry.setEnabled(sample, false)
            assertTrue(PluginRegistry(context).load().none { it.plugin.id == sample && it.enabled })
        } finally {
            registry.setEnabled(sample, false)
        }
    }

    @Test fun runawayScriptIsInterrupted() {
        val exception = runCatching {
            QuickJs.evaluate("(async () => { while (true) {} })()", QuickJs.Bridge { error("Unexpected call") }, 100)
        }.exceptionOrNull()
        assertTrue(exception is IllegalStateException && exception.message.orEmpty().contains("timed out"))
    }

    private fun wrappedZip(files: Map<String, ByteArray>): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            files.forEach { (name, content) ->
                zip.putNextEntry(ZipEntry("plugin/$name"))
                zip.write(content)
                zip.closeEntry()
            }
        }
        return output.toByteArray()
    }
}
