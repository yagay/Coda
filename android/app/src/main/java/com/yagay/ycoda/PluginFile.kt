package com.yagay.ycoda

import android.content.ContentResolver
import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns
import okhttp3.MediaType
import okhttp3.RequestBody
import okio.BufferedSink
import org.json.JSONObject
import java.io.EOFException
import java.io.InputStream
import java.security.MessageDigest
import java.util.UUID

internal class PluginFile(private val resolver: ContentResolver, private val uri: Uri) {
    val handle = UUID.randomUUID().toString()
    val mediaType: String? get() = resolver.getType(uri)
    private val metadata by lazy {
        checkNotNull(resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null))
            .use { cursor ->
                check(cursor.moveToFirst())
                val name = cursor.getString(0) ?: "audio"
                val size = if (cursor.isNull(1)) {
                    checkNotNull(resolver.openAssetFileDescriptor(uri, "r")).use { it.length }
                } else cursor.getLong(1)
                require(size >= 0) { "Android 文件提供程序未返回文件大小" }
                name to size
            }
    }

    val name: String get() = metadata.first
    val size: Long get() = metadata.second

    fun addMetadata(context: Context, result: JSONObject) {
        if (mediaType?.startsWith("audio/") != true) return
        runCatching {
            MediaMetadataRetriever().use { retriever ->
                retriever.setDataSource(context, uri)
                val fields = mapOf("title" to MediaMetadataRetriever.METADATA_KEY_TITLE,
                    "artist" to MediaMetadataRetriever.METADATA_KEY_ARTIST, "album" to MediaMetadataRetriever.METADATA_KEY_ALBUM)
                fields.forEach { (field, key) -> retriever.extractMetadata(key)?.let { result.put(field, it) } }
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.let {
                    result.put("durationMs", it)
                }
            }
        }
    }

    fun md5(deadlineCheck: () -> Unit): String {
        val digest = MessageDigest.getInstance("MD5")
        stream(0, size) { buffer, count ->
            deadlineCheck()
            digest.update(buffer, 0, count)
        }
        return digest.digest().toHexString()
    }

    fun read(offset: Long, length: Long): ByteArray {
        val count = sliceLength(offset, length)
        require(count <= 4_000_000) { "插件单次读取最多 4 MB" }
        val output = java.io.ByteArrayOutputStream(count.toInt())
        stream(offset, count) { buffer, read -> output.write(buffer, 0, read) }
        return output.toByteArray()
    }

    fun requestBody(offset: Long, length: Long, type: MediaType?): RequestBody {
        val count = sliceLength(offset, length)
        return object : RequestBody() {
            override fun contentType() = type
            override fun contentLength() = count
            override fun writeTo(sink: BufferedSink) = stream(offset, count) { buffer, read -> sink.write(buffer, 0, read) }
        }
    }

    private fun sliceLength(offset: Long, length: Long): Long {
        require(offset in 0..size && length >= -1)
        return if (length == -1L) size - offset else minOf(size - offset, length)
    }

    private fun stream(offset: Long, count: Long, consume: (ByteArray, Int) -> Unit) {
        checkNotNull(resolver.openInputStream(uri)).use { input ->
            skip(input, offset)
            val buffer = ByteArray(8_192)
            var remaining = count
            while (remaining > 0) {
                val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                if (read < 0) throw EOFException("文件在读取过程中发生变化")
                consume(buffer, read)
                remaining -= read
            }
        }
    }

    private fun skip(input: InputStream, offset: Long) {
        var remaining = offset
        while (remaining > 0) {
            val skipped = input.skip(remaining)
            if (skipped > 0) remaining -= skipped
            else {
                if (input.read() < 0) throw EOFException("文件偏移超出范围")
                remaining--
            }
        }
    }
}
