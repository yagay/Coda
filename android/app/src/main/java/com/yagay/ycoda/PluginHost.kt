package com.yagay.ycoda

import android.annotation.SuppressLint
import android.content.Context
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Limited host for preview/catalog plugins. Fail closed for unsupported operations. */
class PluginHost(private val context: Context, private val plugin: PluginPackage) {
    private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .callTimeout(15, TimeUnit.SECONDS).build()
    private val prefs = context.getSharedPreferences("plugin-" + plugin.id, Context.MODE_PRIVATE)
    private val allowedHost: (String) -> Boolean = { host ->
        plugin.hosts.any { pattern ->
            val p = pattern.lowercase()
            host.lowercase() == p || (p.startsWith("*.") && host.lowercase().endsWith(p.substring(1)))
        }
    }
    private inner class Bridge(private val finish: (String) -> Unit) {
        @JavascriptInterface fun fetch(url: String, init: String): String = try {
            check(plugin.allowed("net"))
            val options = JSONObject(init)
            val target = url.toHttpUrl()
            require(target.isHttps && target.port == 443 && target.username.isEmpty() && target.password.isEmpty() && allowedHost(target.host))
            require(options.optString("method", "GET").uppercase() == "GET") { "Only GET is supported" }
            val builder = target.newBuilder()
            options.optJSONObject("query")?.let { q -> q.keys().forEach { builder.addQueryParameter(it, q.getString(it)) } }
            client.newCall(Request.Builder().url(builder.build()).build()).execute().use { response ->
                val input = response.body?.byteStream()
                val output = java.io.ByteArrayOutputStream()
                if (input != null) {
                    val buf = ByteArray(8192)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        require(output.size() + n <= 4_000_000)
                        output.write(buf, 0, n)
                    }
                }
                JSONObject().put("status", response.code).put("body", output.toString("UTF-8")).toString()
            }
        } catch (e: Exception) { JSONObject().put("error", e.message ?: "Network error").toString() }
        @JavascriptInterface fun get(key: String, fallback: String): String =
            if (plugin.allowed("storage")) prefs.getString(key, fallback) ?: fallback else fallback
        @JavascriptInterface fun set(key: String, value: String) {
            if (plugin.allowed("storage") && key.length <= 128 && value.length <= 100_000 && prefs.all.size < 128) prefs.edit().putString(key, value).apply()
        }
        @JavascriptInterface fun complete(value: String) { finish(value.take(4_000_000)) }
    }
    @SuppressLint("SetJavaScriptEnabled")
    suspend fun invoke(capability: String, member: String, args: JSONArray): Any? = withContext(Dispatchers.Main) {
        val web = WebView(context.applicationContext)
        try {
            web.settings.javaScriptEnabled = true
            web.settings.allowFileAccess = false
            web.settings.allowContentAccess = false
            web.settings.blockNetworkLoads = true
            web.settings.domStorageEnabled = false
            web.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse =
                    WebResourceResponse("text/plain", "UTF-8", java.io.ByteArrayInputStream(byteArrayOf()))
            }
            val raw = withTimeout(25_000) {
                suspendCancellableCoroutine<String> { cont ->
                    val bridge = Bridge { value -> if (cont.isActive) cont.resume(value) }
                    web.addJavascriptInterface(bridge, "Native")
                    val js = """
                    const registered = {};
                    const module = {exports:{}}; const exports = module.exports;
                    const strings = """ + plugin.strings.toString() + """;
                    const coda = Object.freeze({
                      version:"0.1.0", plugin:{id:""" + JSONObject.quote(plugin.id) + """,version:"1"},
                      sources:{register(def){registered[def.id]=def; return {id:def.id,changed(){}}},error(code,message){return new Error(code+": "+(message||""))}},
                      net:{async fetch(url,init={}){let r=JSON.parse(Native.fetch(String(url),JSON.stringify(init)));if(r.error)throw new Error(r.error);return {status:r.status,ok:r.status>=200&&r.status<300,text:async()=>r.body,json:async()=>JSON.parse(r.body)}}},
                      storage:{get(k,f=null){return JSON.parse(Native.get(k,JSON.stringify(f)))},set(k,v){Native.set(k,JSON.stringify(v))}},
                      device:{platform:"android",language:"zh-Hans",appVersion:"0.1.0"},
                      i18n:{language:()=>"zh-Hans",text:k=>strings[k]||k},log:{debug(){},info(){},warn(){},error(){}}
                    });
                    (async()=>{try{
                    """ + plugin.script + """
                    await module.exports.activate(coda);
                    let cap=registered[""" + JSONObject.quote(plugin.source) + """]?.capabilities[""" + JSONObject.quote(capability) + """];
                    let fn=cap?.[""" + JSONObject.quote(member) + """];
                    if(typeof fn!=="function")throw new Error("unsupported");
                    let result=await fn.apply(cap,""" + args.toString() + """);
                    Native.complete(JSON.stringify({value:result??null}));
                    }catch(e){Native.complete(JSON.stringify({error:String(e)}))}})();
                    """
                    val html = "<html><head><meta http-equiv='Content-Security-Policy' content=\"default-src 'none'; script-src 'unsafe-inline'; connect-src 'none'; frame-src 'none'; form-action 'none'\"></head><body><script>" +
                        js.replace("</script", "<\\/script", ignoreCase = true) + "</script></body></html>"
                    web.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
                }
            }
            val result = JSONObject(raw)
            if (result.has("error")) error(result.getString("error"))
            result.opt("value")
        } finally {
            web.removeJavascriptInterface("Native")
            web.stopLoading()
            web.destroy()
        }
    }
}
