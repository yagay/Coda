package com.yagay.ycoda

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.CookieManagerCompat
import androidx.webkit.Profile
import androidx.webkit.ProfileStore
import androidx.webkit.WebStorageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Cookie
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.resume

internal class PluginWebSession(
    private val activity: Activity,
    private val pluginId: String,
    private val hostAllowed: (String) -> Boolean
) {
    suspend fun open(options: JSONObject, remainingMs: Long): JSONObject = withContext(Dispatchers.Main) {
        withTimeout(remainingMs) {
            webDialogLock.withLock { showWebDialog(options) }
        }
    }

    private suspend fun showWebDialog(options: JSONObject): JSONObject {
        val initial = approvedUrl(options.getString("url"))
        val finish = options.optJSONObject("finish") ?: options.optJSONObject("finishWhen") ?: JSONObject()
        val names = values(finish.opt("cookie")).toSet()
        val prefixes = values(finish.opt("urlPrefix")).map { approvedUrl(it).toString() }
        require(names.isNotEmpty() || prefixes.isNotEmpty()) { "网页会话缺少结束条件" }
        check(WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE) &&
            WebViewFeature.isFeatureSupported(WebViewFeature.DELETE_BROWSING_DATA)) { "当前 Android System WebView 不支持独立插件会话" }
        check(confirm("插件网页验证", "$pluginId 请求打开 ${initial.host}")) { "网页验证已取消" }
        val store = ProfileStore.getInstance()
        val profile = store.getOrCreateProfile(PROFILE_NAME)
        clearPluginWebProfile(profile)
        val manager = profile.cookieManager
        val view = WebView(activity)
        var dialog: AlertDialog? = null
        try {
            WebViewCompat.setProfile(view, PROFILE_NAME)
            manager.setAcceptThirdPartyCookies(view, false)
            view.settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = false
                allowContentAccess = false
                javaScriptCanOpenWindowsAutomatically = false
                mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
                options.optString("userAgent").takeIf { it.isNotBlank() }?.let { userAgentString = it }
            }

            val seeded = options.optJSONArray("cookies") ?: JSONArray()
            for (index in 0 until minOf(seeded.length(), 128)) {
                val item = seeded.getJSONObject(index)
                val domain = item.optString("domain", initial.host).trimStart('.')
                val target = approvedUrl("https://$domain/")
                val builder = Cookie.Builder().name(item.getString("name")).value(item.optString("value"))
                    .hostOnlyDomain(target.host).path(item.optString("path", "/")).secure()
                if (!item.isNull("expires")) builder.expiresAt(item.getLong("expires"))
                suspendCancellableCoroutine { continuation ->
                    manager.setCookie(target.toString(), builder.build().toString()) {
                        if (continuation.isActive) continuation.resume(Unit)
                    }
                }
            }
            val visited = linkedSetOf(initial)
            view.webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
                    checkedUrl(url)?.let { if (visited.size < 64) visited += it }
                }
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                    checkedUrl(request.url.toString()) == null

                override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                    if (checkedUrl(request.url.toString()) == null) {
                        WebResourceResponse("text/plain", "UTF-8", byteArrayOf().inputStream())
                    } else null
            }
            val shown = AlertDialog.Builder(activity)
                .setTitle("$pluginId · " + options.optString("title", initial.host).take(80))
                .setView(view)
                .setNegativeButton("取消", null)
                .show()
            dialog = shown
            view.loadUrl(initial.toString())
            while (shown.isShowing && !activity.isFinishing && !activity.isDestroyed) {
                delay(250)
                val current = view.url?.let(::checkedUrl) ?: continue
                val all = linkedMapOf<Triple<String, String, String>, JSONObject>()
                val detailed = WebViewFeature.isFeatureSupported(WebViewFeature.GET_COOKIE_INFO)
                (visited + current).forEach { url ->
                    val entries = if (detailed) CookieManagerCompat.getCookieInfo(manager, url.toString())
                    else manager.getCookie(url.toString()).orEmpty().split(';')
                    entries.forEach cookieEntry@ { entry ->
                        val cookie = Cookie.parse(url, entry.trim()) ?: return@cookieEntry
                        val profileEntry = JSONObject().put("name", cookie.name).put("value", cookie.value)
                            .put("domain", cookie.domain).put("path", cookie.path)
                        if (cookie.persistent) profileEntry.put("expires", cookie.expiresAt)
                        all[Triple(cookie.domain, cookie.path, cookie.name)] = profileEntry
                    }
                }
                if (all.keys.any { it.third in names } || prefixes.any { current.toString().startsWith(it) }) {
                    return JSONObject().put("url", current.toString()).put("cookies", JSONArray(all.values))
                }
            }
            error("网页验证已取消")
        } finally {
            dialog?.dismiss()
            (view.parent as? android.view.ViewGroup)?.removeView(view)
            view.stopLoading()
            view.destroy()
            withContext(NonCancellable) { clearPluginWebProfile(profile) }
        }
    }

    suspend fun openExternal(url: String, remainingMs: Long): Unit = withContext(Dispatchers.Main) {
        withTimeout(remainingMs) {
            val address = approvedUrl(url)
            check(confirm("打开外部网页", "$pluginId 请求打开 ${address.host}")) { "操作已取消" }
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(address.toString())))
        }
    }

    private suspend fun confirm(title: String, message: String): Boolean = suspendCancellableCoroutine { continuation ->
        if (activity.isFinishing || activity.isDestroyed) {
            continuation.resume(false)
            return@suspendCancellableCoroutine
        }
        val dialog = AlertDialog.Builder(activity).setTitle(title).setMessage(message)
            .setPositiveButton("继续") { _, _ -> if (continuation.isActive) continuation.resume(true) }
            .setNegativeButton("取消") { _, _ -> if (continuation.isActive) continuation.resume(false) }
            .setOnCancelListener { if (continuation.isActive) continuation.resume(false) }
            .show()
        continuation.invokeOnCancellation { activity.runOnUiThread { dialog.dismiss() } }
    }

    private fun approvedUrl(raw: String): HttpUrl =
        requireNotNull(checkedUrl(raw)) { "网页地址必须使用已声明的 HTTPS 域名" }

    private fun checkedUrl(raw: String): HttpUrl? = raw.toHttpUrlOrNull()?.takeIf {
        it.isHttps && it.port == 443 && it.username.isEmpty() && it.password.isEmpty() && hostAllowed(it.host)
    }

    private fun values(value: Any?): List<String> = when (value) {
        is JSONArray -> (0 until value.length()).mapNotNull { value.opt(it) as? String }
        is String -> listOf(value)
        else -> emptyList()
    }

    private companion object {
        const val PROFILE_NAME = "ycoda-plugin-verification"
        val webDialogLock = Mutex()
    }
}

internal suspend fun clearPluginWebProfile(profile: Profile) {
    withTimeout(8_000) {
        suspendCancellableCoroutine<Unit> { continuation ->
            WebStorageCompat.deleteBrowsingData(profile.webStorage) {
                if (continuation.isActive) continuation.resume(Unit)
            }
        }
    }
}
