package com.yagay.ycoda

import android.content.ComponentName
import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.session.MediaBrowser
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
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
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.concurrent.TimeUnit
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

    @Test fun sampleProvidesDiscoverableChart() = runBlocking {
        val result = PluginHost(context, PluginPackage.sample(context))
            .invoke("coda.charts@1", "getToplists", JSONArray()) as JSONArray
        assertEquals("most-played", result.getJSONObject(0).getString("id"))
    }

    @Test fun savedAccountIsRestoredInsideTheCapabilityRuntime() = runBlocking {
        val manifest = JSONObject("""{"id":"auth-test","sources":[{"id":"test","requires":["auth@1","lyrics@1"]}]}""")
        val script = """
            module.exports.activate = coda => {
              let token = "";
              coda.sources.register({id: "test", capabilities: {
                "auth@1": { async restoreSession(credentials) { token = credentials.token; } },
                "lyrics@1": { async getLyrics() { return {lrc: token}; } }
              }});
            };
        """.trimIndent()
        val plugin = PluginPackage(manifest, script, JSONObject())
        val accounts = PluginSecrets(context, plugin)
        accounts.storeAccount("test", """{"credentials":{"token":"test-value"},"nickname":"Test"}""")
        try {
            val result = PluginHost(context, plugin).invoke("lyrics@1", "getLyrics", JSONArray()) as JSONObject
            assertEquals("test-value", result.getString("lrc"))
        } finally {
            accounts.storeAccount("test", null)
        }
    }

    @Test fun mediaBrowserCanReadDownloadLibraryRoot() {
        val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        val connection = MediaBrowser.Builder(context, token).buildAsync()
        val browser = connection.get(10, TimeUnit.SECONDS)
        try {
            val root = callOnMain { browser.getLibraryRoot(null) }.get(10, TimeUnit.SECONDS).value
            assertEquals("ycoda.downloads", root?.mediaId)
            val page = callOnMain { browser.getChildren(checkNotNull(root).mediaId, 0, 20, null) }
                .get(10, TimeUnit.SECONDS)
            assertNotNull(page.value)
        } finally {
            callOnMain { MediaController.releaseFuture(connection) }
        }
    }

    @Test fun mediaControllerStillPlaysLocalAudio() {
        val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        val connection = MediaController.Builder(context, token).buildAsync()
        val controller = connection.get(10, TimeUnit.SECONDS)
        val fixture = File.createTempFile("ycoda-playback", ".wav", context.cacheDir)
        try {
            fixture.writeBytes(waveFixture())
            callOnMain {
                controller.setMediaItem(MediaItem.fromUri(Uri.fromFile(fixture)))
                controller.prepare()
                controller.play()
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (System.nanoTime() < deadline) {
                val played = callOnMain {
                    check(controller.playerError == null) { controller.playerError.toString() }
                    controller.currentPosition > 0 || controller.playbackState == Player.STATE_ENDED
                }
                if (played) return
                Thread.sleep(30)
            }
            error("Media session did not start playback")
        } finally {
            callOnMain {
                controller.stop()
                controller.clearMediaItems()
                MediaController.releaseFuture(connection)
            }
            fixture.delete()
        }
    }

    private fun waveFixture(): ByteArray {
        val sampleRate = 8_000
        val dataSize = sampleRate * 2
        return ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".encodeToByteArray())
            putInt(36 + dataSize)
            put("WAVEfmt ".encodeToByteArray())
            putInt(16)
            putShort(1)
            putShort(1)
            putInt(sampleRate)
            putInt(sampleRate * 2)
            putShort(2)
            putShort(16)
            put("data".encodeToByteArray())
            putInt(dataSize)
        }.array()
    }

    private fun <T> callOnMain(block: () -> T): T {
        val result = java.util.concurrent.FutureTask(block)
        InstrumentationRegistry.getInstrumentation().runOnMainSync(result)
        return result.get()
    }

    @Test fun localPlaylistMutationsPersistAcrossInstances() {
        val library = LocalPlaylists(context)
        val song = JSONObject().put("id", "track-one").put("source", "example")
        val id = library.create("Test playlist", song).last().id
        try {
            library.addSong(id, song)
            library.rename(id, "Renamed playlist")
            val reloaded = LocalPlaylists(context).read().single { it.id == id }
            assertEquals("Renamed playlist", reloaded.name)
            assertEquals(1, reloaded.songs.size)
            library.removeSong(id, song)
            assertTrue(LocalPlaylists(context).read().single { it.id == id }.songs.isEmpty())
        } finally {
            library.delete(id)
        }
        assertTrue(LocalPlaylists(context).read().none { it.id == id })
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
