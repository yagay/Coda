package com.yagay.ycoda

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal data class LocalPlaylist(val id: String, val name: String, val songs: List<JSONObject>)

internal class LocalPlaylists(context: Context) {
    private val prefs = context.getSharedPreferences("local-playlists", Context.MODE_PRIVATE)

    fun read(): List<LocalPlaylist> {
        val data = JSONArray(prefs.getString("playlists", "[]"))
        return List(data.length()) { index ->
            decode(data.getJSONObject(index))
        }
    }

    fun create(name: String, song: JSONObject? = null): List<LocalPlaylist> = update { lists ->
        lists + LocalPlaylist(UUID.randomUUID().toString(), validateName(name), listOfNotNull(song))
    }

    fun rename(id: String, name: String): List<LocalPlaylist> = change(id) { it.copy(name = validateName(name)) }

    fun addSong(id: String, song: JSONObject): List<LocalPlaylist> = change(id) { playlist ->
        playlist.copy(songs = (playlist.songs + song).distinctBy(::songIdentity))
    }

    fun removeSong(id: String, song: JSONObject): List<LocalPlaylist> = change(id) { playlist ->
        playlist.copy(songs = playlist.songs.filter { songIdentity(it) != songIdentity(song) })
    }

    fun delete(id: String): List<LocalPlaylist> = update { lists -> lists.filterNot { it.id == id } }
    fun replace(playlists: List<LocalPlaylist>): List<LocalPlaylist> = update { playlists }

    private fun change(id: String, change: (LocalPlaylist) -> LocalPlaylist): List<LocalPlaylist> = update { lists ->
        check(lists.any { it.id == id })
        lists.map { if (it.id == id) change(it) else it }
    }

    private fun update(change: (List<LocalPlaylist>) -> List<LocalPlaylist>): List<LocalPlaylist> = synchronized(lock) {
        val updated = change(read())
        val data = JSONArray(updated.map(::encode))
        check(prefs.edit().putString("playlists", data.toString()).commit())
        updated
    }

    private fun validateName(name: String): String =
        name.trim().also { require(it.isNotEmpty() && it.length <= 80) { "请输入 1 到 80 个字符的歌单名称" } }

    companion object {
        private val lock = Any()

        fun decode(entry: JSONObject): LocalPlaylist {
            val songs = entry.getJSONArray("songs")
            return LocalPlaylist(entry.getString("id"), entry.getString("name"), List(songs.length(), songs::getJSONObject))
        }

        fun encode(playlist: LocalPlaylist): JSONObject =
            JSONObject().put("id", playlist.id).put("name", playlist.name).put("songs", JSONArray(playlist.songs))
    }
}
