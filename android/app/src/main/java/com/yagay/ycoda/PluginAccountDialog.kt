package com.yagay.ycoda

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

@Composable
internal fun PluginAccountDialog(context: Context, source: PluginSource, dismiss: () -> Unit) {
    val secrets = remember(source) { PluginSecrets(context, source.plugin) }
    val host = remember(source) { PluginHost(context, source.plugin) }
    var account by remember(source) { mutableStateOf<JSONObject?>(null) }
    var qrImage by remember(source) { mutableStateOf<Bitmap?>(null) }
    var status by remember(source) { mutableStateOf("") }
    var statusKey by remember(source) { mutableStateOf<String?>(null) }
    var ready by remember(source) { mutableStateOf(false) }
    var busy by remember(source) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(source) {
        try {
            account = withContext(Dispatchers.IO) { secrets.account(source.id)?.let(::JSONObject) }
            ready = true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            status = failure.message ?: "无法读取账号"
        }
    }

    fun login() {
        busy = true
        status = "正在取得登录二维码"
        scope.launch {
            try {
                val response = host.invoke("auth@1", "createQr", JSONArray(), source.id) as JSONObject
                val key = response.getString("key")
                statusKey = key
                qrImage = withContext(Dispatchers.Default) { qrBitmap(response) }
                status = response.optString("prompt").ifBlank { "请使用音乐平台的 App 扫码" }
                repeat(75) {
                    delay(2_000)
                    val result = host.invoke("auth@1", "checkLogin", JSONArray().put(key), source.id) as JSONObject
                    when (result.optString("status")) {
                        "waiting" -> Unit
                        "scanned" -> status = "已扫码，请在音乐平台确认"
                        "confirmed" -> {
                            val credentials = result.getJSONObject("credentials")
                            val saved = JSONObject().put("credentials", credentials)
                                .put("nickname", result.optString("nickname", source.id))
                            withContext(Dispatchers.IO) { secrets.storeAccount(source.id, saved.toString()) }
                            account = saved
                            status = "已登录"
                            return@launch
                        }
                        "expired" -> {
                            status = "二维码已过期"
                            return@launch
                        }
                        else -> error(result.optString("message").ifBlank { "平台登录失败" })
                    }
                }
                status = "二维码等待超时"
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                status = failure.message ?: "平台登录失败"
            } finally {
                statusKey = null
                qrImage = null
                busy = false
            }
        }
    }

    fun logout() {
        busy = true
        scope.launch {
            try {
                host.invoke("auth@1", "logout", JSONArray(), source.id)
                withContext(Dispatchers.IO) { secrets.storeAccount(source.id, null) }
                account = null
                status = "已退出账号"
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                status = failure.message ?: "退出账号失败"
            } finally {
                busy = false
            }
        }
    }

    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("${source.id} 账号") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                account?.let { Text(it.optString("nickname", source.id)) }
                qrImage?.let { Image(it.asImageBitmap(), "登录二维码", Modifier.size(224.dp)) }
                if (status.isNotBlank()) Text(status)
                if (busy && statusKey == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        },
        confirmButton = {
            if (account == null) TextButton(enabled = ready && !busy, onClick = ::login) { Text("扫码登录") }
            else TextButton(enabled = !busy, onClick = ::logout) { Text("退出账号") }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("关闭") } }
    )
}

private fun qrBitmap(response: JSONObject): Bitmap {
    val image = response.optString("imageBase64").takeIf { it.isNotBlank() }
    if (image != null) {
        require(image.length <= 3_000_000) { "二维码图片过大" }
        val bytes = Base64.getMimeDecoder().decode(image.substringAfter("base64,", image))
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        require(bounds.outWidth in 1..2048 && bounds.outHeight in 1..2048) { "二维码图片无效" }
        return checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
    }
    val url = response.getString("url")
    val grid = QRCodeWriter().encode(url, BarcodeFormat.QR_CODE, 512, 512)
    val pixels = IntArray(grid.width * grid.height) { index ->
        if (grid.get(index % grid.width, index / grid.width)) 0xff000000.toInt() else 0xffffffff.toInt()
    }
    return Bitmap.createBitmap(pixels, grid.width, grid.height, Bitmap.Config.ARGB_8888)
}
