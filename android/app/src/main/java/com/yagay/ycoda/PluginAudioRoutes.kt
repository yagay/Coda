package com.yagay.ycoda

import org.json.JSONArray
import org.json.JSONObject

internal object PluginAudioRoutes {
    fun foreignSong(track: JSONObject, sourceId: String): JSONObject {
        val artists = JSONArray()
        val raw = track.opt("artists")
        when (raw) {
            is JSONArray -> for (i in 0 until raw.length()) {
                val value = raw.opt(i)
                val name = if (value is JSONObject) value.optString("name") else value as? String
                if (!name.isNullOrBlank()) artists.put(name)
            }
            is String -> if (raw.isNotBlank()) artists.put(raw)
        }
        val album = track.opt("album")
        val result = JSONObject().put("source", sourceId)
            .put("title", track.optString("title")).put("artists", artists)
            .put("album", if (album is JSONObject) album.optString("name") else album as? String ?: "")
            .put("durationMs", track.optLong("durationMs"))
        if (track.has("id") && !track.isNull("id")) result.put("id", track.optString("id"))
        if (track.has("songId") && !track.isNull("songId")) result.put("songId", track.opt("songId"))
        track.optJSONObject("data")?.let { result.put("data", it) }
        return result
    }

    fun candidates(track: JSONObject, origin: PluginSource, sources: List<PluginSource>): List<Pair<PluginSource, JSONObject>> = buildList {
        if (origin.supports("playback.audio@1", "getAudioSource")) add(origin to track)
        for (source in sources) {
            if (source.id == origin.id && source.plugin.id == origin.plugin.id) continue
            if (!source.supports("playback.audio@1", "getAudioSource")) continue
            if (source.plugin.manifest.optBoolean("lx")) {
                LxSource.track(track, origin.id)?.let { add(source to it) }
            } else if (source.value("playback.audio@1", "foreignSongs") == true) {
                add(source to foreignSong(track, origin.id))
            }
        }
    }
}
