package com.yagay.ycoda

import android.app.DownloadManager
import android.content.Context
import android.net.Uri
import android.os.Environment
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

internal class MusicDownloads(private val context: Context) {
    private val manager = context.getSystemService(DownloadManager::class.java)
    private val prefs = context.getSharedPreferences("music-downloads", Context.MODE_PRIVATE)

    data class Entry(val id: Long, val song: JSONObject, val status: Int, val progress: Int?, val uri: Uri?) {
        val label: String get() = when (status) {
            DownloadManager.STATUS_SUCCESSFUL -> "可离线播放"
            DownloadManager.STATUS_RUNNING -> progress?.let { "下载中 $it%" } ?: "下载中"
            DownloadManager.STATUS_PAUSED -> "已暂停"
            DownloadManager.STATUS_PENDING -> "等待下载"
            else -> "下载失败"
        }
    }

    fun read(): List<Entry> = synchronized(lock) {
        val saved = records()
        if (saved.isEmpty()) return@synchronized emptyList()
        val entries = mutableMapOf<Long, Entry>()
        manager.query(DownloadManager.Query().setFilterById(*saved.keys.toLongArray())).use { cursor ->
            val idColumn = cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_ID)
            val statusColumn = cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)
            val sizeColumn = cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
            val receivedColumn = cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
            while (cursor.moveToNext()) {
                val id = cursor.getLong(idColumn)
                val song = saved[id] ?: continue
                val status = cursor.getInt(statusColumn)
                val size = cursor.getLong(sizeColumn)
                val uri = if (status == DownloadManager.STATUS_SUCCESSFUL) manager.getUriForDownloadedFile(id) else null
                val percent = if (size > 0) (cursor.getLong(receivedColumn).toDouble() * 100 / size).toInt().coerceIn(0, 100) else null
                entries[id] = Entry(id, song, status, percent, uri)
            }
        }
        saved.entries.reversed().map { (id, song) ->
            entries[id] ?: Entry(id, song, DownloadManager.STATUS_FAILED, null, null)
        }
    }

    fun enqueue(song: JSONObject, address: Uri, format: String): List<Entry> = synchronized(lock) {
        require(address.scheme == "https" && !address.host.isNullOrBlank())
        val existing = read().firstOrNull { songIdentity(it.song) == songIdentity(song) && it.status != DownloadManager.STATUS_FAILED }
        if (existing != null) return@synchronized read()
        val extension = format.lowercase(Locale.ROOT).takeIf { it in setOf("mp3", "m4a", "aac", "wav", "flac", "ogg", "opus") } ?: "audio"
        val download = DownloadManager.Request(address)
            .setTitle(song.optString("title"))
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            .setDestinationInExternalFilesDir(context, Environment.DIRECTORY_MUSIC, "${UUID.randomUUID()}.$extension")
        val saved = records()
        val id = manager.enqueue(download)
        try {
            save(saved + (id to song))
        } catch (failure: Exception) {
            manager.remove(id)
            throw failure
        }
        read()
    }

    fun remove(id: Long): List<Entry> = synchronized(lock) {
        manager.remove(id)
        save(records() - id)
        read()
    }

    private fun records(): Map<Long, JSONObject> {
        val entries = JSONArray(prefs.getString("entries", "[]"))
        return (0 until entries.length()).associate { index ->
            entries.getJSONObject(index).let { it.getLong("id") to it.getJSONObject("song") }
        }
    }

    private fun save(entries: Map<Long, JSONObject>) {
        val data = JSONArray(entries.map { (id, song) -> JSONObject().put("id", id).put("song", song) })
        check(prefs.edit().putString("entries", data.toString()).commit())
    }

    private companion object {
        val lock = Any()
    }
}
