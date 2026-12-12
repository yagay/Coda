package com.yagay.ycoda

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.util.Locale
import java.util.UUID

/** Only known packages and fixed public intents; never forward plugin-supplied URLs or credentials. */
internal object PluginQrHandoff {
    data class Target(val label: String, val packageName: String, val scanUri: String? = null)
    data class Channel(val id: String?, val name: String, val hint: String)

    fun target(source: String, channel: String?, label: String = ""): Target? {
        val key = (channel.orEmpty() + " " + label).lowercase(Locale.ROOT)
        val wx = key.contains("wechat") || key.contains("weixin") || key.contains("微信") || channel == "wx"
        val qq = !wx && (key.contains("qq") || channel == "tx")
        if (source == "qq" || source == "kugou" || source == "bodian") {
            if (wx) return Target("微信", "com.tencent.mm", "weixin://scanqrcode")
            if (qq || source == "qq" && channel == null) return Target("QQ", "com.tencent.mobileqq", "mqqapi://qrcode/scan_qrcode?")
        }
        return when (source) {
            "netease" -> Target("网易云音乐", "com.netease.cloudmusic")
            "kugou" -> Target("酷狗音乐", "com.kugou.android")
            "bodian" -> Target("波点音乐", "cn.wenyu.bodian")
            "qishui" -> Target("汽水音乐", "com.luna.music")
            "qq" -> Target("QQ 音乐", "com.tencent.qqmusic")
            else -> null
        }
    }

    fun channels(source: PluginSource): List<Channel> {
        val values = source.value("auth@1", "qrChannels") as? org.json.JSONArray
        val declared = if (values == null) emptyList() else (0 until values.length()).mapNotNull { i ->
            val item = values.optJSONObject(i) ?: return@mapNotNull null
            val id = item.optString("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            Channel(id, item.optString("name", id), item.optString("singleDeviceHint").ifBlank { item.optString("prompt") })
        }.distinctBy { it.id }
        return declared.ifEmpty { listOf(Channel(null, "默认扫码", "")) }
    }

    fun installed(context: Context, target: Target): Boolean =
        context.packageManager.getLaunchIntentForPackage(target.packageName) != null

    /** Return true when an app was launched, not when a scanner screen was verified. */
    fun launch(context: Context, target: Target): Boolean {
        val scan = target.scanUri?.let {
            Intent(Intent.ACTION_VIEW, Uri.parse(it)).setPackage(target.packageName)
        }
        if (scan != null && scan.resolveActivity(context.packageManager) != null &&
            runCatching { context.startActivity(scan.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess) return true
        val launcher = context.packageManager.getLaunchIntentForPackage(target.packageName) ?: return false
        return runCatching { context.startActivity(launcher.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
    }

    fun save(context: Context, bitmap: Bitmap): Uri {
        val resolver = context.contentResolver
        val collection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = checkNotNull(resolver.insert(collection, ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "YCoda-login-" + UUID.randomUUID() + ".png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/YCoda")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        })) { "无法创建登录二维码图片" }
        try {
            checkNotNull(resolver.openOutputStream(uri)).use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) { "无法保存登录二维码" }
            }
            check(resolver.update(uri, ContentValues().apply {
                put(MediaStore.Images.Media.IS_PENDING, 0)
            }, null, null) > 0)
            return uri
        } catch (failure: Throwable) {
            remove(context, uri)
            throw failure
        }
    }

    fun remove(context: Context, uri: Uri) {
        runCatching { context.contentResolver.delete(uri, null, null) }
    }
}
