package com.yagay.ycoda

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.SystemClock
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.LifecycleOwner
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

@Composable
internal fun PluginAccountDialog(context: Context, source: PluginSource, dismiss: () -> Unit) {
    val secrets = remember(source) { PluginSecrets(context, source.plugin) }
    val host = remember(source) { PluginHost(context, source.plugin) }
    val channels = remember(source) { PluginQrHandoff.channels(source) }
    var channel by remember(source) { mutableStateOf(channels.first()) }
    var account by remember(source) { mutableStateOf<JSONObject?>(null) }
    var qrImage by remember(source) { mutableStateOf<Bitmap?>(null) }
    var savedImage by remember(source) { mutableStateOf<Uri?>(null) }
    var status by remember(source) { mutableStateOf("") }
    var handoffStatus by remember(source) { mutableStateOf("") }
    var statusKey by remember(source) { mutableStateOf<String?>(null) }
    var ready by remember(source) { mutableStateOf(false) }
    var busy by remember(source) { mutableStateOf(false) }
    var saving by remember(source) { mutableStateOf(false) }
    var loginJob by remember(source) { mutableStateOf<Job?>(null) }
    val scope = rememberCoroutineScope()
    val wake = remember(source) { Channel<Unit>(Channel.CONFLATED) }
    val lifecycle = (context as? LifecycleOwner)?.lifecycle
    val target = PluginQrHandoff.target(source.id, channel.id, channel.name)
    val installed = target?.let { PluginQrHandoff.installed(context, it) } == true

    DisposableEffect(lifecycle, wake) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) wake.trySend(Unit)
        }
        lifecycle?.addObserver(observer)
        onDispose { lifecycle?.removeObserver(observer); wake.close() }
    }

    LaunchedEffect(source) {
        try {
            account = withContext(Dispatchers.IO) { secrets.account(source.id)?.let(::JSONObject) }
            ready = true
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) { status = failure.message ?: "无法读取账号" }
    }

    fun login() {
        if (busy || !ready || account != null) return
        busy = true
        handoffStatus = ""
        val selected = channel
        loginJob = scope.launch {
            try {
                // Refresh once when an unscanned code expires while YCoda is visible.
                // Never refresh repeatedly in another app or after a code has been scanned.
                for (attempt in 0..1) {
                    var key: String? = null
                    var confirmed = false
                    var scanned = false
                    var refresh = false
                    try {
                        status = "正在取得登录二维码"
                        val args = JSONArray().apply { selected.id?.let { put(it) } }
                        val response = host.invoke("auth@1", "createQr", args, source.id) as JSONObject
                        key = response.getString("key")
                        statusKey = key
                        qrImage = withContext(Dispatchers.Default) { qrBitmap(response) }
                        status = response.optString("prompt").ifBlank { "请使用音乐平台 App 扫码" }
                        val deadline = SystemClock.elapsedRealtime() + 150_000L
                        while (SystemClock.elapsedRealtime() < deadline) {
                            withTimeoutOrNull(2_000L) { wake.receiveCatching() }
                            val result = host.invoke("auth@1", "checkLogin", JSONArray().put(key), source.id) as JSONObject
                            when (result.optString("status")) {
                                "waiting" -> Unit
                                "scanned" -> { scanned = true; status = "已扫码，请在官方 App 确认" }
                                "confirmed" -> {
                                    val credentials = result.getJSONObject("credentials")
                                    val saved = JSONObject().put("credentials", credentials)
                                        .put("nickname", result.optString("nickname", source.id))
                                    withContext(Dispatchers.IO) { secrets.storeAccount(source.id, saved.toString()) }
                                    account = saved
                                    confirmed = true
                                    status = "已登录"
                                    return@launch
                                }
                                "expired" -> { status = "二维码已过期"; break }
                                else -> error(result.optString("message").ifBlank { "平台登录失败" })
                            }
                        }
                        if (status != "二维码已过期") status = "二维码等待超时"
                        refresh = attempt == 0 && !scanned && lifecycle?.currentState?.isAtLeast(Lifecycle.State.RESUMED) == true
                    } finally {
                        statusKey = null
                        qrImage = null
                        val image = savedImage
                        savedImage = null
                        handoffStatus = ""
                        withContext(NonCancellable + Dispatchers.IO) {
                            image?.let { PluginQrHandoff.remove(context, it) }
                            if (!confirmed && key != null && source.supports("auth@1", "cancelQr")) {
                                runCatching { host.invoke("auth@1", "cancelQr", JSONArray().put(key), source.id) }
                            }
                        }
                    }
                    if (!refresh) break
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { status = failure.message ?: "平台登录失败" }
            finally { busy = false }
        }
    }

    fun handoff(openApp: Boolean) {
        val image = qrImage ?: return
        val key = statusKey ?: return
        if (saving) return
        saving = true
        scope.launch {
            var created: Uri? = null
            var adopted = false
            try {
                if (savedImage == null) {
                    withContext(Dispatchers.IO) { created = PluginQrHandoff.save(context, image) }
                    if (statusKey != key || qrImage !== image) return@launch
                    savedImage = created
                    adopted = true
                }
                if (statusKey != key) return@launch
                val launched = openApp && target != null && PluginQrHandoff.launch(context, target)
                handoffStatus = if (launched) "二维码已保存，请在官方 App 的扫一扫中选择相册图片。"
                    else "二维码已保存到 Pictures/YCoda，请在扫码 App 中从相册选择。"
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { handoffStatus = failure.message ?: "二维码保存失败" }
            finally {
                if (!adopted) withContext(NonCancellable + Dispatchers.IO) { created?.let { PluginQrHandoff.remove(context, it) } }
                saving = false
            }
        }
    }

    fun logout() {
        busy = true
        scope.launch {
            try {
                if (source.supports("auth@1", "logout")) host.invoke("auth@1", "logout", JSONArray(), source.id)
                withContext(Dispatchers.IO) { secrets.storeAccount(source.id, null) }
                account = null
                status = "已退出账号"
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) { status = failure.message ?: "退出账号失败" }
            finally { busy = false }
        }
    }

    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text(source.name + " 账号") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                account?.let { Text(it.optString("nickname", source.id)) }
                if (account == null && channels.size > 1) {
                    Text("登录渠道")
                    channels.forEach { item ->
                        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            RadioButton(selected = channel == item, enabled = !busy && !saving, onClick = { channel = item })
                            Text(item.name)
                        }
                    }
                }
                qrImage?.let {
                    Image(it.asImageBitmap(), "登录二维码", Modifier.size(224.dp))
                    if (channel.hint.isNotBlank()) Text(channel.hint, style = MaterialTheme.typography.bodySmall)
                    if (target != null && installed) {
                        Button(enabled = !saving, onClick = { handoff(true) }, modifier = Modifier.fillMaxWidth()) {
                            Text("保存二维码并打开" + target.label)
                        }
                    } else if (target != null) Text("未检测到" + target.label + "，可手动保存二维码。")
                    OutlinedButton(enabled = !saving, onClick = { handoff(false) }, modifier = Modifier.fillMaxWidth()) {
                        Text(if (savedImage != null) "二维码已保存" else "保存登录二维码")
                    }
                    TextButton(enabled = !saving, onClick = {
                        scope.launch { loginJob?.cancelAndJoin(); login() }
                    }) { Text("刷新二维码") }
                    Text("登录成功、过期或关闭登录时会清理本次保存的二维码。请勿分享二维码。", style = MaterialTheme.typography.bodySmall)
                }
                if (status.isNotBlank()) Text(status)
                if (handoffStatus.isNotBlank()) Text(handoffStatus)
                if (saving || busy && statusKey == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        },
        confirmButton = {
            if (account == null) TextButton(enabled = ready && !busy && source.supports("auth@1", "createQr") && source.supports("auth@1", "checkLogin"), onClick = ::login) { Text("扫码登录") }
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
