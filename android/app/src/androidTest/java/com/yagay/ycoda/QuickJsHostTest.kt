package com.yagay.ycoda

import android.content.ComponentName
import android.content.ContentValues
import android.net.Uri
import android.provider.MediaStore
import android.webkit.CookieManager
import android.webkit.WebView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.session.MediaBrowser
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.test.platform.app.InstrumentationRegistry
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class QuickJsHostTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun foreignAudioSourceReceivesOriginalPlatformAndSdkShape() = runBlocking {
        val originManifest = JSONObject("""{"id":"origin-test","sources":[{"id":"origin","requires":["search@1"]}]}""")
        val foreignManifest = JSONObject("""{"id":"foreign-test","sources":[{"id":"foreign","requires":["playback.audio@1"]}]}""")
        val originScript = """module.exports.activate = coda => coda.sources.register({id:"origin", capabilities:{"search@1":{async searchSongs(){return {items:[]}}}}});"""
        val foreignScript = """
            module.exports.activate = coda => coda.sources.register({
              id:"foreign", capabilities:{"playback.audio@1":{
                foreignSongs:true, async getAudioSource(song){
                  if(song.source !== "origin" || song.artists[0] !== "Singer" || song.album !== "Album" || song.data.key !== "kept") throw new Error("shape");
                  return {url:"https://example.com/test.mp3",quality:"standard"};
                }
              }}
            });
        """.trimIndent()
        val result = registerPlugins(context, listOf(
            PluginRegistry.Installed(PluginPackage(originManifest, originScript, JSONObject()), true),
            PluginRegistry.Installed(PluginPackage(foreignManifest, foreignScript, JSONObject()), true)
        ))
        val origin = result.sources.first { it.id == "origin" }
        val track = JSONObject("""{"id":"123","title":"Song","artists":[{"name":"Singer"}],"album":{"name":"Album"},"data":{"key":"kept"}}""")
        val (source, payload) = PluginAudioRoutes.candidates(track, origin, result.sources).single()
        val audio = PluginHost(context, source.plugin).invoke("playback.audio@1","getAudioSource",JSONArray().put(payload).put("standard"),source.id) as JSONObject
        assertEquals("https://example.com/test.mp3", audio.getString("url"))
    }

    @Test fun registrationReportsActualMembersAndMissingSources() = runBlocking {
        val manifest = JSONObject("""{"id":"registration-test","sources":[{"id":"one","requires":["search@1","coda.home@1"]},{"id":"missing","requires":["search@1"]}]}""")
        val script = """
            module.exports.activate = coda => coda.sources.register({
              id: "one", capabilities: {
                "search@1": { async searchSongs() { return {items: []}; } },
                "coda.home@1": { blocks: [{slot: "songs", layout: "songs"}], async getHomeFeed() { return {songs: []}; } }
              }
            });
        """.trimIndent()
        val plugin = PluginPackage(manifest, script, JSONObject())
        val result = registerPlugins(context, listOf(PluginRegistry.Installed(plugin, true)))
        assertEquals(listOf("one"), result.sources.map { it.id })
        assertTrue(result.sources.single().supports("search@1", "searchSongs"))
        assertTrue(!result.sources.single().supports("search@1", "searchArtists"))
        assertTrue(result.sources.single().value("coda.home@1", "blocks") is JSONArray)
        assertTrue(result.failures.getValue(plugin.id).contains("missing"))
    }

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

    @Test fun lxPromiseEventsAndExistingWrapperUpgrade() = runBlocking {
        val script = """
            const { on, send, EVENT_NAMES } = globalThis.lx;
            on(EVENT_NAMES.request, async () => 'https://example.com/test.mp3').then(() =>
              send(EVENT_NAMES.inited, {sources:{wy:{type:'music',actions:['musicUrl'],qualitys:['128k']}}})
            );
        """.trimIndent()
        val candidate = PluginRegistry(context).inspect(LxSource.archive(context, script, "example.com").inputStream())
        val plugin = candidate.plugin
        val marker = "\nmodule.exports.activate = coda => activateLxSource(coda, "
        val old = plugin.copy(script = "function activateLxSource() { throw new Error('old adapter'); }" +
            marker + plugin.script.substringAfterLast(marker))
        val registered = PluginHost(context, old).registrations()
        assertTrue(registered.has(old.id))
        assertTrue(LxSource.runtimeScript(context, old.copy(signerFingerprint = "signed")) == old.script)
    }

    @Test fun importedLxScriptResolvesPlayUrlAndLyrics() = runBlocking {
        val text = """
            const {on, send, EVENT_NAMES, utils} = globalThis.lx;
            on(EVENT_NAMES.request, async ({source, action, info}) => {
                if (source !== 'wy' || info.musicInfo.songmid !== '123') throw new Error('unexpected track');
                if (action === 'musicUrl') {
                    if (info.type !== '128k' || utils.buffer.bufToString(utils.buffer.from('音乐')) !== '音乐') throw new Error('invalid LX bridge');
                    return 'https://example.com/audio.mp3';
                }
                return {lyric: '[00:01]测试'};
            });
            send(EVENT_NAMES.inited, {sources: {wy: {type: 'music', actions: ['musicUrl','lyric'], qualitys: ['128k']}}});
        """.trimIndent()
        val artifact = LxSource.archive(context, text, "example.com")
        val plugin = PluginRegistry(context).inspect(artifact.inputStream()).plugin
        val song = checkNotNull(LxSource.track(JSONObject().put("id", "123"), "netease"))
        val host = PluginHost(context, plugin)
        val source = host.invoke("playback.audio@1", "getAudioSource", JSONArray().put(song).put("standard")) as JSONObject
        val lyrics = host.invoke("lyrics@1", "getLyrics", JSONArray().put(song)) as JSONObject
        assertEquals("https://example.com/audio.mp3", source.getString("url"))
        assertEquals("[00:01]测试", lyrics.getString("lrc"))
    }

    @Test fun cloudFileBridgeReadsOnlySelectedHandleAndSlice() = runBlocking {
        val resolver = context.contentResolver
        val uri = checkNotNull(resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "ycoda-cloud-test.bin")
            put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
        }))
        try {
            checkNotNull(resolver.openOutputStream(uri)).use { it.write("abcdef".encodeToByteArray()) }
            val script = """
                module.exports.activate = coda => coda.sources.register({
                  id: "test", capabilities: {"coda.cloud@1": {
                    async uploadCloudFile(handle) {
                      const info = await coda.files.describe(handle);
                      const bytes = await coda.files.read(handle, 2, 3);
                      if (info.size !== 6 || info.md5 !== "e80b5017098950fc58aad83c8c14978e") throw new Error("metadata");
                      if (coda.codec.utf8.decode(bytes) !== "cde") throw new Error("slice");
                      try { await coda.files.read("invalid", 0, 1); } catch (_) { return; }
                      throw new Error("foreign handle was accepted");
                    }
                  }}
                });
            """.trimIndent()
            val manifest = JSONObject("""{"id":"file-test","permissions":["files.pick","net"],"sources":[{"id":"test","requires":["coda.cloud@1"]}]}""")
            val plugin = PluginPackage(manifest, script, JSONObject())
            PluginHost(context, plugin).uploadCloudAudio("test", PluginFile(resolver, uri))
        } finally {
            resolver.delete(uri, null, null)
        }
    }

    @Test fun webVerificationProfileKeepsCookiesOutOfDefaultProfile() = runBlocking {
        assumeTrue(callOnMain {
            WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) &&
                WebViewFeature.isFeatureSupported(WebViewFeature.DELETE_BROWSING_DATA)
        })
        val name = "ycoda-profile-test-" + UUID.randomUUID()
        val url = "https://ycoda-test.invalid/"
        val written = CompletableFuture<Boolean>()
        val view = callOnMain {
            WebView(context).also {
                WebViewCompat.setProfile(it, name)
                ProfileStore.getInstance().getOrCreateProfile(name).cookieManager
                    .setCookie(url, "ycodaTest=isolated; Secure; Path=/") { accepted -> written.complete(accepted) }
            }
        }
        try {
            assertTrue(written.get(10, TimeUnit.SECONDS))
            callOnMain {
                val privateCookies = ProfileStore.getInstance().getOrCreateProfile(name).cookieManager.getCookie(url)
                assertTrue(privateCookies.orEmpty().contains("ycodaTest=isolated"))
                assertTrue(CookieManager.getInstance().getCookie(url).orEmpty().isEmpty())
            }
        } finally {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                view.destroy()
                val profile = ProfileStore.getInstance().getOrCreateProfile(name)
                clearPluginWebProfile(profile)
                assertTrue(profile.cookieManager.getCookie(url).orEmpty().isEmpty())
            }
        }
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

    @Test fun fixedAutoMixHandsOffToTheAlreadyPlayingSecondTrack() {
        val prefs = context.getSharedPreferences("automix", android.content.Context.MODE_PRIVATE)
        val wasEnabled = prefs.getBoolean("enabled", false)
        val originalDuration = prefs.getInt("seconds", 8)
        val wasBeatAligned = prefs.getBoolean("beatAlignment", true)
        prefs.edit().putBoolean("enabled", true).putInt("seconds", 3).putBoolean("beatAlignment", false).commit()
        val token = SessionToken(context, ComponentName(context, PlaybackService::class.java))
        val connection = MediaController.Builder(context, token).buildAsync()
        val controller = connection.get(10, TimeUnit.SECONDS)
        val fixture = File.createTempFile("ycoda-automix", ".wav", context.cacheDir)
        try {
            fixture.writeBytes(waveFixture(6))
            val uri = Uri.fromFile(fixture)
            callOnMain {
                controller.setMediaItems(listOf(
                    MediaItem.Builder().setUri(uri).setMediaId("fade-out").build(),
                    MediaItem.Builder().setUri(uri).setMediaId("fade-in").build()
                ))
                controller.prepare()
                controller.play()
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12)
            while (System.nanoTime() < deadline) {
                val position = callOnMain {
                    if (controller.currentMediaItem?.mediaId == "fade-in") controller.currentPosition else null
                }
                if (position != null) {
                    assertTrue("Second deck should already have played: position=$position", position >= 250)
                    return
                }
                Thread.sleep(30)
            }
            error("Fixed AutoMix did not move to the second track")
        } finally {
            callOnMain {
                controller.stop()
                controller.clearMediaItems()
                MediaController.releaseFuture(connection)
            }
            prefs.edit().putBoolean("enabled", wasEnabled).putInt("seconds", originalDuration)
                .putBoolean("beatAlignment", wasBeatAligned).commit()
            fixture.delete()
        }
    }

    @Test fun beatAlignmentDecodesLocalPcmAndFindsTransition() = runBlocking {
        val fixture = File.createTempFile("ycoda-beats", ".wav", context.cacheDir)
        try {
            val audio = ByteBuffer.wrap(waveFixture(16)).order(ByteOrder.LITTLE_ENDIAN)
            val rate = 8_000
            for (sample in 0 until 16 * rate) {
                val phase = sample % (rate / 2)
                if (phase in 720..799) audio.putShort(44 + sample * 2, 16_000)
            }
            fixture.writeBytes(audio.array())
            val uri = Uri.fromFile(fixture)
            val plan = checkNotNull(BeatAlignment.plan(context, uri, uri, 16_000, 3_000))
            assertTrue(plan.startMs in 12_500..13_000)
            assertTrue(plan.incomingMs in 70..110)
        } finally {
            fixture.delete()
        }
    }

    private fun waveFixture(seconds: Int = 1): ByteArray {
        val sampleRate = 8_000
        val dataSize = sampleRate * 2 * seconds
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
