package com.yagay.ycoda

import android.content.Context
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Cookie
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Buffer
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.MessageDigest
import java.security.KeyFactory
import java.security.SecureRandom
import java.security.spec.MGF1ParameterSpec
import java.security.spec.RSAPublicKeySpec
import java.security.spec.X509EncodedKeySpec
import java.math.BigInteger
import java.util.Base64
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.Inflater
import java.util.zip.InflaterInputStream
import javax.crypto.Mac
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource
import javax.crypto.spec.SecretKeySpec

internal class PluginCallException(val code: String, message: String) : IllegalStateException(message)
private class PluginTransportException(val code: String, message: String) : IllegalArgumentException(message)

class PluginHost(private val context: Context, private val plugin: PluginPackage) {
    private val storageId = plugin.id + (plugin.signerFingerprint?.let { "-$it" } ?: "")
    private val prefs = context.getSharedPreferences("plugin-" + storageId, Context.MODE_PRIVATE)
    private val cookiePrefs = context.getSharedPreferences("plugin-cookies-" + storageId, Context.MODE_PRIVATE)
    private val secrets = PluginSecrets(context, plugin)

    suspend fun invoke(capability: String, member: String, args: JSONArray, source: String = plugin.source): Any? =
        evaluate(capability, member, args, source, null)

    internal suspend fun uploadCloudAudio(source: String, file: PluginFile) {
        require(plugin.allowed("files.pick")) { "插件未声明文件访问权限" }
        require(plugin.allowed("net")) { "插件未声明联网权限" }
        evaluate("coda.cloud@1", "uploadCloudFile", JSONArray().put(file.handle), source, file)
    }

    internal suspend fun registrations(): JSONObject =
        evaluate("", "activate", JSONArray(), plugin.source, null, probe = true) as JSONObject

    private data class QrSession(val event: suspend (JSONObject) -> Unit, val wait: suspend () -> Unit)

    internal suspend fun loginQrSession(source: String, channel: String?,
        onEvent: suspend (JSONObject) -> Unit, awaitPoll: suspend () -> Unit): JSONObject =
        evaluate("auth@1", "qrSession", JSONArray().apply { channel?.let { put(it) } },
            source, null, qr = QrSession(onEvent, awaitPoll)) as JSONObject

    private suspend fun evaluate(capability: String, member: String, args: JSONArray, source: String, file: PluginFile?,
        probe: Boolean = false, qr: QrSession? = null): Any? =
        withContext(Dispatchers.IO) {
            fun asset(name: String) = context.assets.open(name).bufferedReader().use { it.readText() }
            val sources = JSONObject()
            val declared = plugin.manifest.getJSONArray("sources")
            for (i in 0 until declared.length()) {
                val source = declared.getJSONObject(i)
                sources.put(source.getString("id"), source)
            }
            require(sources.has(source)) { "Unknown plugin source: $source" }
            val language = Locale.getDefault().toLanguageTag()
            val setup = JSONObject()
                .put("hostVersion", "0.1.0")
                .put("pluginID", plugin.id)
                .put("pluginVersion", plugin.manifest.optString("version", "1"))
                .put("language", language)
                .put("device", JSONObject().put("platform", "android").put("appVersion", "0.1.0")
                    .put("language", language).put("osVersion", Build.VERSION.RELEASE).put("deviceId", deviceId()))
                .put("locales", plugin.locales)
                .put("sources", sources)
            val restore = if (!probe && (capability != "auth@1" || member in setOf("logout", "getProfile", "getMembership"))) {
                secrets.account(source)?.let { JSONObject(it).optJSONObject("credentials") }
            } else null
            val script = buildString {
                appendLine(asset("coda-android-bridge.js"))
                appendLine("const codaCall = androidBridge(globalThis.__codaHost, JSON.parse(" + JSONObject.quote(setup.toString()) + "));")
                if (qr != null) appendLine("const codaQrTransport = globalThis.__codaHost;")
                appendLine("delete globalThis.__codaHost;")
                appendLine(asset("coda-plugin-preload.js"))
                appendLine("(async () => {")
                appendLine("try {")
                appendLine("(0, eval)(" + JSONObject.quote(LxSource.runtimeScript(context, plugin)) + ");")
                appendLine("await codaCall(globalThis.__coda_activate__);")
                if (restore != null) {
                    val restoreArgs = listOf(source, "auth@1", "restoreSession", JSONArray().put(restore).toString())
                        .joinToString(", ", transform = JSONObject::quote)
                    appendLine("try { await codaCall(globalThis.__coda_invoke__, $restoreArgs); } " +
                        "catch (error) { if (error.code !== 'unsupported') throw error; }")
                }
                if (probe) appendLine("const value = null;")
                else if (qr != null) {
                    appendLine("const qrSource = " + JSONObject.quote(source) + ";")
                    appendLine("const qrArgs = " + JSONObject.quote(args.toString()) + ";")
                    appendLine("""
                        const qrCall = (member, args) => codaCall(globalThis.__coda_invoke__, qrSource, 'auth@1', member, JSON.stringify(args));
                        const qrHost = (method, args) => {
                            const reply = JSON.parse(codaQrTransport(JSON.stringify([method, args])));
                            if (reply.error) throw Object.assign(new Error(reply.error.message), reply.error);
                            return reply.value;
                        };
                        const value = await (async () => {
                            let key;
                            let confirmed = false;
                            try {
                                const created = await qrCall('createQr', JSON.parse(qrArgs));
                                key = created.key;
                                qrHost('auth.qrEvent', [{type:'created', response:created}]);
                                const deadline = Date.now() + 150000;
                                while (Date.now() < deadline) {
                                    qrHost('auth.qrWait', []);
                                    const result = await qrCall('checkLogin', [key]);
                                    if (result.status === 'confirmed') { confirmed = true; return result; }
                                    if (result.status === 'expired' || result.status === 'error') return result;
                                    if (result.status === 'scanned') qrHost('auth.qrEvent', [{type:'scanned'}]);
                                    else if (result.status !== 'waiting') throw new Error('Unknown QR status');
                                }
                                return {status:'timeout'};
                            } finally {
                                if (key && !confirmed) {
                                    try { await qrCall('cancelQr', [key]); } catch (_) {}
                                }
                            }
                        })();
                    """.trimIndent())
                }
                else appendLine("const value = await codaCall(globalThis.__coda_invoke__, " +
                    listOf(source, capability, member, args.toString()).joinToString(", ", transform = JSONObject::quote) + ");")
                appendLine("return JSON.stringify({value: value ?? null});")
                appendLine("} catch (error) { return JSON.stringify({error: String(error), code: String(error && error.code || error && error.name || 'script')}); }")
                appendLine("finally { globalThis.__coda_deactivate__(); }")
                appendLine("})()")
            }
            val timeout = if (qr != null) 210_000 else if (!probe && (file != null || plugin.allowed("ui.web") || plugin.allowed("files.pick"))) 120_000 else TIMEOUT_MS
            val sessionJob = kotlin.coroutines.coroutineContext[kotlinx.coroutines.Job]
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout.toLong())
            val files = linkedMapOf<String, PluginFile>()
            if (file != null) files[file.handle] = file
            val registrations = JSONObject()
            var blockedTransport: PluginTransportException? = null
            val bridge = QuickJs.Bridge { call ->
                var method = "unknown"
                try {
                    val request = JSONArray(call)
                    method = request.getString(0)
                    val arguments = request.getJSONArray(1)
                    val value = if (method == "auth.qrEvent" && qr != null) {
                        runBlocking {
                            if (sessionJob?.isActive == false) throw kotlinx.coroutines.CancellationException()
                            qr.event(arguments.getJSONObject(0))
                        }
                        JSONObject.NULL
                    } else if (method == "auth.qrWait" && qr != null) {
                        runBlocking {
                            if (sessionJob?.isActive == false) throw kotlinx.coroutines.CancellationException()
                            qr.wait()
                            if (sessionJob?.isActive == false) throw kotlinx.coroutines.CancellationException()
                        }
                        JSONObject.NULL
                    } else if (method == "sources.register") {
                        val id = arguments.getString(0)
                        require(sources.has(id)) { "未声明的音源：$id" }
                        registrations.put(id, arguments.getJSONObject(1))
                        JSONObject.NULL
                    } else dispatch(method, arguments, deadline, files)
                    JSONObject().put("value", value).toString()
                } catch (error: Exception) {
                    val transport = error as? PluginTransportException
                    if (transport != null) blockedTransport = transport
                    val code = transport?.code ?: "host"
                    PluginDiagnostics.record(plugin.id, source, "bridge.$method", transport?.code ?: error.javaClass.simpleName)
                    JSONObject().put("error", JSONObject().put("code", code)
                        .put("message", error.message ?: "Host operation failed")).toString()
                }
            }
            val result = try {
                JSONObject(QuickJs.evaluate(script, bridge, timeout))
            } catch (failure: Exception) {
                PluginDiagnostics.record(plugin.id, source, "$capability.$member", failure.javaClass.simpleName)
                throw failure
            }
            if (result.has("error")) {
                // Do not log plugin-supplied text, credentials, URLs or request bodies.
                android.util.Log.w("YCodaPlugin", "${plugin.id}/$source $capability.$member failed")
                val code = result.optString("code", "script")
                PluginDiagnostics.record(plugin.id, source, "$capability.$member", code)
                val transport = blockedTransport
                val message = when {
                    transport != null && (code == "signer" || code == transport.code) -> transport.message.orEmpty()
                    code == "membership-required" -> "平台要求当前账号具有相应会员权益，请登录并确认歌曲播放权限。"
                    else -> result.getString("error")
                }
                throw PluginCallException(code, "${plugin.id} · $capability.$member: " + message)
            }
            PluginDiagnostics.record(plugin.id, source, "$capability.$member", "ok")
            if (probe) registrations else result.opt("value")
        }

    private fun dispatch(method: String, args: JSONArray, deadline: Long, files: MutableMap<String, PluginFile>): Any? = when (method) {
        "log" -> JSONObject.NULL
        "timer.wait" -> {
            Thread.sleep(minOf(args.getLong(0).coerceAtLeast(0), remaining(deadline)))
            JSONObject.NULL
        }
        "net.fetch" -> fetch(args.getJSONObject(0), args.opt(1), deadline)
        "ui.webSession" -> {
            check(plugin.allowed("ui.web")) { "插件未声明网页验证权限" }
            val activity = context as? android.app.Activity ?: error("网页验证需要前台窗口")
            runBlocking { PluginWebSession(activity, plugin.id, ::allowedHost).open(args.getJSONObject(0), remaining(deadline)) }
        }
        "ui.openExternal" -> {
            val activity = context as? android.app.Activity ?: error("打开网页需要前台窗口")
            runBlocking { PluginWebSession(activity, plugin.id, ::allowedHost).openExternal(args.getString(0), remaining(deadline)) }
            JSONObject.NULL
        }
        "ui.toast" -> {
            val message = "${plugin.id} · " + args.getString(0).take(160)
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                android.widget.Toast.makeText(context.applicationContext, message, android.widget.Toast.LENGTH_SHORT).show()
            }
            JSONObject.NULL
        }
        "files.pick" -> {
            check(plugin.allowed("files.pick")) { "插件未声明文件访问权限" }
            check(files.size < 16) { "插件调用已达到文件句柄上限" }
            val screen = context as? MainActivity ?: error("文件选择需要前台窗口")
            val formats = args.optJSONObject(0)?.optJSONArray("types") ?: JSONArray()
            val mimeTypes = (0 until minOf(formats.length(), 32)).mapNotNull { i ->
                val type = formats.getString(i).lowercase(Locale.ROOT).trim()
                if ('/' in type) type else android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(type.trimStart('.'))
            }.distinct().ifEmpty { listOf("*/*") }.toTypedArray()
            val uri = runBlocking { withTimeout(remaining(deadline)) { screen.pickPluginFile(mimeTypes) } }
            uri?.let { PluginFile(context.contentResolver, it).also { selected -> files[selected.handle] = selected }.handle } ?: JSONObject.NULL
        }
        "files.describe" -> getFile(files, args.getString(0)).let { selected ->
            JSONObject().put("name", selected.name).put("extension", selected.name.substringAfterLast('.', ""))
                .put("size", selected.size).put("md5", selected.md5 { remaining(deadline) })
                .put("isAudio", selected.mediaType?.startsWith("audio/") == true).also { selected.addMetadata(context, it) }
        }
        "files.read" -> binary(getFile(files, args.getString(0)).read(args.optLong(1), args.optLong(2, 4_000_000)))
        "net.upload" -> {
            val options = args.getJSONObject(0)
            val selected = getFile(files, options.getString("file"))
            val headers = options.getJSONObject("headers")
            val type = headers.keys().asSequence().firstOrNull { it.equals("content-type", true) }
                ?.let { headers.getString(it) } ?: selected.mediaType
            val upload = selected.requestBody(options.optLong("offset"), options.optLong("length", -1), type?.toMediaTypeOrNull())
            fetch(options, null, deadline, upload)
        }
        "url.parse" -> parseUrl(args.getString(0), args.optString(1).takeUnless { args.isNull(1) })
        "cookies.list" -> {
            check(plugin.allowed("net"))
            val domain = if (args.isNull(0)) null else args.getString(0).trimStart('.')
            JSONArray(cookies().filter { domain == null || it.domain.equals(domain, true) }.map { cookie ->
                JSONObject().put("name", cookie.name).put("value", cookie.value).put("domain", cookie.domain)
                    .put("path", cookie.path).put("expires", if (cookie.persistent) cookie.expiresAt else JSONObject.NULL)
            })
        }
        "cookies.set" -> {
            check(plugin.allowed("net"))
            val data = args.getJSONObject(0)
            val domain = data.getString("domain").trimStart('.')
            require(allowedHost(domain.lowercase(Locale.ROOT)))
            val builder = Cookie.Builder().name(data.getString("name")).value(data.optString("value"))
                .domain(domain).path(data.optString("path", "/")).secure()
            if (!data.isNull("expires")) builder.expiresAt(data.getLong("expires"))
            saveCookie(builder.build())
            JSONObject.NULL
        }
        "cookies.remove" -> {
            check(plugin.allowed("net"))
            val name = args.optString(0).takeUnless { args.isNull(0) }
            val domain = args.optString(1).takeUnless { args.isNull(1) }?.trimStart('.')
            val edit = cookiePrefs.edit()
            cookies().filter { (name == null || it.name == name) && (domain == null || it.domain.equals(domain, true)) }
                .forEach { edit.remove(cookieKey(it)) }
            edit.apply()
            JSONObject.NULL
        }
        "multipart" -> multipart(args.getJSONArray(0))
        "storage.get" -> if (plugin.allowed("storage")) {
            val key = args.getString(0)
            if (key.startsWith("__coda.")) null else prefs.getString(key, null)?.let { JSONTokener(it).nextValue() }
        } else null
        "storage.set" -> {
            val key = args.getString(0)
            val value = if (args.isNull(1)) null else args.getString(1)
            if (plugin.allowed("storage") && !key.startsWith("__coda.") && key.length <= 128 &&
                (value == null || (value.length <= 100_000 && (prefs.contains(key) || prefs.all.size < 128)))) {
                prefs.edit().putString(key, value).apply()
            }
            JSONObject.NULL
        }
        "storage.keys" -> JSONArray(if (plugin.allowed("storage")) prefs.all.keys.filterNot { it.startsWith("__coda.") }.sorted() else emptyList())
        "secrets.get" -> secrets.get(args.getString(0)) ?: JSONObject.NULL
        "secrets.set" -> {
            secrets.set(args.getString(0), args.optString(1).takeUnless { args.isNull(1) })
            JSONObject.NULL
        }
        "secrets.legacy" -> JSONObject.NULL
        "utf8.encode" -> binary(args.getString(0).encodeToByteArray())
        "latin1.encode" -> binary(latin1(args.getString(0)))
        "text.decode" -> bytes(args.get(0)).toString(charset(args.getString(1).trim('"', '\'')))
        "atob" -> Base64.getDecoder().decode(args.getString(0).filterNot(Char::isWhitespace)).toString(Charsets.ISO_8859_1)
        "btoa" -> Base64.getEncoder().encodeToString(latin1(args.getString(0)))
        "base64.encode" -> if (args.optBoolean(1)) Base64.getUrlEncoder().withoutPadding().encodeToString(bytes(args.get(0)))
            else Base64.getEncoder().encodeToString(bytes(args.get(0)))
        "base64.decode" -> {
            val text = args.getString(0).filterNot(Char::isWhitespace)
            binary(Base64.getUrlDecoder().decode(text.replace('+', '-').replace('/', '_')))
        }
        "hex.encode" -> bytes(args.get(0)).toHexString()
        "hex.decode" -> binary(args.getString(0).hexToByteArray())
        "bytes.concat" -> {
            val output = ByteArrayOutputStream()
            val parts = args.getJSONArray(0)
            for (i in 0 until parts.length()) {
                val part = bytes(parts.get(i))
                require(output.size() + part.size <= MAX_BYTES)
                output.write(part)
            }
            binary(output.toByteArray())
        }
        "zlib.inflate" -> binary(inflate(bytes(args.get(0)), args.getString(1)))
        "zlib.deflate" -> binary(deflate(bytes(args.get(0)), args.getString(1)))
        "hash" -> binary(MessageDigest.getInstance(hashName(args.getString(0))).digest(bytes(args.get(1))))
        "cipher" -> binary(cipher(args.getJSONObject(0)))
        "rsa" -> binary(rsa(bytes(args.get(0)), args.getString(1), args.getString(2)))
        "hmac" -> {
            val algorithm = "Hmac" + hashName(args.getString(0)).replace("-", "")
            val key = bytes(args.get(1))
            val mac = Mac.getInstance(algorithm)
            mac.init(SecretKeySpec(if (key.isEmpty()) byteArrayOf(0) else key, algorithm))
            binary(mac.doFinal(bytes(args.get(2))))
        }
        "random" -> binary(ByteArray(args.getInt(0).also { require(it in 0..65536) }).also(SecureRandom()::nextBytes))
        "uuid" -> UUID.randomUUID().toString()
        "decrypt.schemes" -> JSONObject().put("audio", JSONArray()).put("lyrics", JSONArray(listOf("qrc", "krc", "lrcx")))
        "decrypt.lyrics" -> PluginLyrics.decrypt(args.getString(0), args.getString(1))
        "decrypt.lrcxFactors" -> PluginLyrics.factors(args.getString(0))
        "decrypt.lrcxTiming" -> PluginLyrics.timing(args.getLong(0), args.getLong(1), args.getInt(2))?.let { (start, duration) ->
            JSONObject().put("start", start).put("duration", duration)
        } ?: JSONObject.NULL
        else -> error("Unsupported plugin host operation: $method")
    }

    private fun getFile(files: Map<String, PluginFile>, handle: String): PluginFile {
        check(plugin.allowed("files.pick")) { "插件未声明文件访问权限" }
        return requireNotNull(files[handle]) { "文件未获授权或句柄已过期" }
    }

    private fun fetch(options: JSONObject, body: Any?, deadline: Long, upload: RequestBody? = null): JSONObject {
        check(plugin.allowed("net")) { "Plugin did not request network access" }
        var target = options.getString("url").toHttpUrl()
        var method = options.getString("method")
        var payload = body?.takeUnless { it == JSONObject.NULL }?.let(::bytes)
        val headers = options.getJSONObject("headers")
        val redirect = options.optString("redirect", "follow")
        val limit = if (upload == null) 15_000L else 90_000L
        val timeout = options.optLong("timeout").takeIf { it > 0 } ?: limit
        val requestDeadline = minOf(deadline, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout.coerceAtMost(limit)))
        val firstHost = target.host
        for (hop in 0..5) {
            if (!target.isHttps) throw PluginTransportException("cleartext-blocked",
                "插件使用不安全的 HTTP 服务；请等待插件作者提供 HTTPS 接口，避免泄露账号数据。")
            if (target.port != 443) throw PluginTransportException("port-blocked", "插件使用未支持的 HTTPS 端口")
            if (target.username.isNotEmpty() || target.password.isNotEmpty())
                throw PluginTransportException("url-credentials-blocked", "不允许在请求地址中携带账号密码")
            if (!allowedHost(target.host)) throw PluginTransportException("host-not-declared", "插件未声明请求域名权限")
            val request = Request.Builder().url(target)
            headers.keys().forEach { key ->
                val lower = key.lowercase(Locale.ROOT)
                if (lower !in transportHeaders && (target.host == firstHost || lower !in privateHeaders)) {
                    request.header(key, headers.getString(key))
                }
            }
            options.optString("userAgent").takeIf { it.isNotBlank() && it != "null" }?.let {
                if (request.build().header("User-Agent") == null) request.header("User-Agent", it)
            }
            val useCookies = options.optBoolean("cookies", true)
            if (useCookies && request.build().header("Cookie") == null) {
                val cookieHeader = cookies().filter { it.matches(target) }.sortedByDescending { it.path.length }
                    .joinToString("; ") { "${it.name}=${it.value}" }
                if (cookieHeader.isNotEmpty()) request.header("Cookie", cookieHeader)
            }
            val contentType = headers.keys().asSequence().firstOrNull { it.equals("content-type", true) }
                ?.let { headers.getString(it).toMediaTypeOrNull() }
            val requestBody = upload ?: when (method) {
                "GET", "HEAD" -> null
                "POST", "PUT", "PATCH" -> (payload ?: byteArrayOf()).toRequestBody(contentType)
                else -> payload?.toRequestBody(contentType)
            }
            request.method(method, requestBody)
            val call = client.newCall(request.build())
            call.timeout().timeout(remaining(requestDeadline), TimeUnit.MILLISECONDS)
            call.execute().use { response ->
                if (useCookies) Cookie.parseAll(target, response.headers).forEach(::saveCookie)
                val location = response.header("Location")
                if (location != null && response.code in redirectCodes && redirect != "manual") {
                    check(upload == null) { "插件上传地址重定向已拒绝" }
                    check(redirect == "follow" && hop < 5) { "Redirect rejected" }
                    target = target.resolve(location) ?: error("Invalid redirect URL")
                    if (response.code in setOf(301, 302, 303) && method != "HEAD") {
                        method = "GET"
                        payload = null
                    }
                } else {
                    val responseHeaders = JSONObject()
                    response.headers.names().forEach { name ->
                        responseHeaders.put(name.lowercase(Locale.ROOT), response.headers.values(name).joinToString(", "))
                    }
                    return JSONObject().put("status", response.code).put("statusText", response.message)
                        .put("url", response.request.url.toString()).put("redirected", hop > 0)
                        .put("headers", responseHeaders).put("setCookies", JSONArray(response.headers.values("Set-Cookie")))
                        .put("bytesSent", upload?.contentLength() ?: -1)
                        .put("body", binary(response.body?.byteStream()?.let(::boundedRead) ?: byteArrayOf()))
                }
            }
        }
        error("Redirect limit exceeded")
    }

    private fun allowedHost(host: String): Boolean = PluginDomains.allows(plugin.hosts, host)

    private fun deviceId(): String = synchronized(deviceLock) {
        prefs.getString("__coda.deviceId", null) ?: UUID.randomUUID().toString().also {
            prefs.edit().putString("__coda.deviceId", it).apply()
        }
    }

    private fun parseUrl(input: String, base: String?): JSONObject {
        val url = (if (base == null) input.toHttpUrlOrNull() else base.toHttpUrlOrNull()?.resolve(input))
            ?: error("Invalid URL")
        return JSONObject().put("protocol", url.scheme + ":").put("username", url.encodedUsername)
            .put("password", url.encodedPassword).put("hostname", if (':' in url.host) "[${url.host}]" else url.host)
            .put("port", if (url.port == HttpUrl.defaultPort(url.scheme)) "" else url.port.toString())
            .put("pathname", url.encodedPath).put("search", url.encodedQuery?.let { "?$it" } ?: "")
            .put("hash", url.encodedFragment?.let { "#$it" } ?: "")
    }

    private fun cookieKey(cookie: Cookie): String = "${cookie.domain}\n${cookie.path}\n${cookie.name}"

    private fun cookies(): List<Cookie> = cookiePrefs.all.mapNotNull { (key, value) ->
        val url = "https://" + key.substringBefore('\n') + "/"
        val cookie = url.toHttpUrlOrNull()?.let { Cookie.parse(it, value as? String ?: return@mapNotNull null) }
        if (cookie != null && cookie.expiresAt > System.currentTimeMillis()) cookie
        else {
            cookiePrefs.edit().remove(key).apply()
            null
        }
    }

    private fun saveCookie(cookie: Cookie) {
        val key = cookieKey(cookie)
        if (cookie.expiresAt <= System.currentTimeMillis()) cookiePrefs.edit().remove(key).apply()
        else if (cookie.toString().length <= 4_096 && (cookiePrefs.contains(key) || cookiePrefs.all.size < 256)) {
            cookiePrefs.edit().putString(key, cookie.toString()).apply()
        }
    }

    private fun multipart(fields: JSONArray): JSONObject {
        val builder = MultipartBody.Builder().setType(MultipartBody.FORM)
        var total = 0
        for (index in 0 until fields.length()) {
            val field = fields.getJSONObject(index)
            val content = bytes(field.get("value"))
            total += content.size
            require(total <= MAX_BYTES)
            val file = field.optString("filename").takeUnless { field.isNull("filename") }
            val type = field.optString("contentType").toMediaTypeOrNull()
            builder.addFormDataPart(field.getString("name"), file, content.toRequestBody(type))
        }
        val body = builder.build()
        require(body.contentLength() <= MAX_BYTES)
        val buffer = Buffer()
        body.writeTo(buffer)
        return JSONObject().put("body", binary(buffer.readByteArray())).put("contentType", body.contentType().toString())
    }

    private fun cipher(options: JSONObject): ByteArray {
        val algorithm = when (options.getString("algorithm")) {
            "aes" -> "AES"
            "des" -> "DES"
            "3des" -> "DESede"
            else -> error("Unsupported cipher")
        }
        val mode = options.getString("mode").uppercase(Locale.ROOT)
        require(mode in setOf("ECB", "CBC", "CTR", "GCM"))
        val padded = options.getBoolean("padding") && (mode == "ECB" || mode == "CBC")
        val cipher = Cipher.getInstance("$algorithm/$mode/" + if (padded) "PKCS5Padding" else "NoPadding")
        val encrypt = options.getBoolean("encrypt")
        val operation = if (encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE
        val key = SecretKeySpec(bytes(options.get("key")), algorithm)
        val input = bytes(options.get("data"))
        val iv = options.opt("iv")?.takeUnless { it == JSONObject.NULL }?.let(::bytes)
        when (mode) {
            "ECB" -> cipher.init(operation, key)
            "GCM" -> {
                val tag = options.opt("tag")?.takeUnless { it == JSONObject.NULL }?.let(::bytes) ?: byteArrayOf()
                cipher.init(operation, key, GCMParameterSpec(if (tag.isEmpty()) 128 else tag.size * 8, requireNotNull(iv)))
                options.opt("aad")?.takeUnless { it == JSONObject.NULL }?.let { cipher.updateAAD(bytes(it)) }
                return cipher.doFinal(if (encrypt) input else input + tag)
            }
            else -> cipher.init(operation, key, IvParameterSpec(iv ?: ByteArray(cipher.blockSize)))
        }
        return cipher.doFinal(input)
    }

    private fun rsa(input: ByteArray, encoded: String, padding: String): ByteArray {
        val factory = KeyFactory.getInstance("RSA")
        val key = if (padding == "none" && encoded.matches(Regex("[0-9a-fA-F]+"))) {
            factory.generatePublic(RSAPublicKeySpec(BigInteger(encoded, 16), BigInteger.valueOf(65537)))
        } else {
            val raw = encoded.lineSequence().filterNot { it.startsWith("-----") }.joinToString("").filterNot(Char::isWhitespace)
            factory.generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(raw)))
        }
        val algorithm = when (padding) {
            "none" -> "NoPadding"
            "pkcs1" -> "PKCS1Padding"
            "oaep" -> "OAEPWithSHA-1AndMGF1Padding"
            "oaep-sha256" -> "OAEPWithSHA-256AndMGF1Padding"
            else -> error("Unsupported RSA padding")
        }
        val cipher = Cipher.getInstance("RSA/ECB/$algorithm")
        if (padding == "oaep-sha256") {
            cipher.init(Cipher.ENCRYPT_MODE, key, OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT))
        } else cipher.init(Cipher.ENCRYPT_MODE, key)
        return cipher.doFinal(input)
    }

    private fun remaining(deadline: Long): Long =
        TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()).also { check(it > 0) { "Plugin execution timed out" } }

    private fun bytes(value: Any): ByteArray = when (value) {
        is String -> value.encodeToByteArray()
        is JSONObject -> value.getString("\$bytes").hexToByteArray()
        is JSONArray -> ByteArray(value.length().also { require(it <= MAX_BYTES) }) { index ->
            value.getInt(index).also { require(it in 0..255) }.toByte()
        }
        else -> error("Expected plugin byte data")
    }

    private fun binary(bytes: ByteArray) = JSONObject().put("\$bytes", bytes.toHexString())

    private fun latin1(text: String): ByteArray = ByteArray(text.length) { i ->
        text[i].code.also { require(it <= 255) }.toByte()
    }

    private fun boundedRead(input: InputStream): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) return output.toByteArray()
            require(output.size() + count <= MAX_BYTES) { "Plugin data exceeds size limit" }
            output.write(buffer, 0, count)
        }
    }

    private fun inflate(data: ByteArray, format: String): ByteArray {
        if (format == "auto") {
            if (data.size >= 2 && data[0] == 0x1f.toByte() && data[1] == 0x8b.toByte()) return inflate(data, "gzip")
            return try { inflate(data, "zlib") } catch (_: java.util.zip.ZipException) { inflate(data, "raw") }
        }
        if (format == "gzip") return GZIPInputStream(data.inputStream()).use(::boundedRead)
        require(format == "zlib" || format == "raw")
        val inflater = Inflater(format == "raw")
        return try { InflaterInputStream(data.inputStream(), inflater).use(::boundedRead) }
        finally { inflater.end() }
    }

    private fun deflate(data: ByteArray, format: String): ByteArray {
        val output = ByteArrayOutputStream()
        if (format == "gzip") {
            GZIPOutputStream(output).use { it.write(data) }
        } else {
            require(format == "zlib" || format == "raw")
            val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, format == "raw")
            try { DeflaterOutputStream(output, deflater).use { it.write(data) } }
            finally { deflater.end() }
        }
        return output.toByteArray()
    }

    private fun hashName(name: String) = when (name.lowercase(Locale.ROOT).replace("-", "")) {
        "md5" -> "MD5"
        "sha1" -> "SHA-1"
        "sha256" -> "SHA-256"
        "sha384" -> "SHA-384"
        "sha512" -> "SHA-512"
        else -> error("Unsupported digest: $name")
    }

    private companion object {
        const val TIMEOUT_MS = 25_000
        const val MAX_BYTES = 4_000_000
        val deviceLock = Any()
        val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).build()
        val redirectCodes = setOf(301, 302, 303, 307, 308)
        val transportHeaders = setOf("host", "content-length", "transfer-encoding", "connection")
        val privateHeaders = setOf("authorization", "proxy-authorization", "cookie")
    }
}
