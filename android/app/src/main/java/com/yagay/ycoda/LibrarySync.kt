package com.yagay.ycoda

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.UUID

internal data class LibraryRevision(val counter: Long, val writer: String) : Comparable<LibraryRevision> {
    override fun compareTo(other: LibraryRevision): Int =
        compareValuesBy(this, other, LibraryRevision::counter, LibraryRevision::writer)
}

internal data class LibraryRecord(val revision: LibraryRevision, val value: String?)

internal class LibrarySync(context: Context) {
    private val resolver = context.contentResolver
    private val prefs = context.getSharedPreferences("library-sync", Context.MODE_PRIVATE)
    val folder: Uri? get() = prefs.getString("folder", null)?.let(Uri::parse)

    fun connect(uri: Uri) {
        check(DocumentsContract.isTreeUri(uri))
        val edit = prefs.edit().putString("folder", uri.toString())
        if (folder != uri) edit.remove("records")
        check(edit.commit())
    }

    data class Update(val records: Map<String, LibraryRecord>) {
        val favorites: List<JSONObject> get() = values("favorite:")
        val playlists: List<LocalPlaylist> get() = values("playlist:").map(LocalPlaylists::decode)

        private fun values(prefix: String): List<JSONObject> =
            records.entries.filter { it.key.startsWith(prefix) && it.value.value != null }
                .sortedByDescending { it.value.revision }
                .map { JSONObject(checkNotNull(it.value.value)) }
    }

    fun synchronize(uri: Uri, favorites: List<JSONObject>, playlists: List<LocalPlaylist>): Update {
        val device = prefs.getString("device", null) ?: UUID.randomUUID().toString().also {
            check(prefs.edit().putString("device", it).commit())
        }
        val local = mutableMapOf<String, String>()
        favorites.asReversed().forEach { local["favorite:" + JSONArray(songIdentity(it)).toString()] = it.toString() }
        playlists.asReversed().forEach { local["playlist:" + it.id] = LocalPlaylists.encode(it).toString() }
        val previous = prefs.getString("records", null)?.let(::decode).orEmpty()
        val rootId = DocumentsContract.getTreeDocumentId(uri)
        val parent = DocumentsContract.buildDocumentUriUsingTree(uri, rootId)
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(uri, rootId)
        val ownName = "$PREFIX$device.json"
        var own: Uri? = null
        val remote = ArrayList<Map<String, LibraryRecord>>()
        val columns = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME)
        checkNotNull(resolver.query(children, columns, null, null, null)).use { cursor ->
            while (cursor.moveToNext()) {
                val name = cursor.getString(1) ?: continue
                if (!name.startsWith(PREFIX) || !name.endsWith(".json")) continue
                val document = DocumentsContract.buildDocumentUriUsingTree(uri, cursor.getString(0))
                if (name == ownName) own = document
                runCatching { decode(read(document)) }.getOrNull()?.let(remote::add)
            }
        }
        val merged = merge(device, previous, local, remote)
        val serialized = encode(merged)
        val bytes = serialized.encodeToByteArray()
        require(bytes.size <= MAX_BYTES) { "同步资料库超过大小限制" }
        val target = own ?: checkNotNull(DocumentsContract.createDocument(resolver, parent, "application/json", ownName))
        checkNotNull(resolver.openOutputStream(target, "wt")).use { it.write(bytes) }
        return Update(merged)
    }

    fun confirm(update: Update) {
        check(prefs.edit().putString("records", encode(update.records)).commit())
    }

    private fun read(document: Uri): String {
        val output = ByteArrayOutputStream()
        checkNotNull(resolver.openInputStream(document)).use { input ->
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                require(output.size() + count <= MAX_BYTES)
                output.write(buffer, 0, count)
            }
        }
        return output.toByteArray().decodeToString(throwOnInvalidSequence = true)
    }

    companion object {
        private const val PREFIX = "ycoda-library-"
        private const val MAX_BYTES = 16 * 1024 * 1024

        internal fun merge(
            device: String,
            previous: Map<String, LibraryRecord>,
            local: Map<String, String>,
            remote: List<Map<String, LibraryRecord>>
        ): Map<String, LibraryRecord> {
            val combined = previous.toMutableMap()
            for (snapshot in remote) for ((id, record) in snapshot) {
                val known = combined[id]
                if (known == null || record.revision > known.revision) combined[id] = record
            }
            var next = combined.values.maxOfOrNull { it.revision.counter } ?: 0L
            for (id in previous.keys + local.keys) {
                val before = previous[id]?.value
                val after = local[id]
                if (before != after) {
                    check(next < Long.MAX_VALUE) { "无效的同步版本" }
                    combined[id] = LibraryRecord(LibraryRevision(++next, device), after)
                }
            }
            return combined
        }

        private fun decode(raw: String): Map<String, LibraryRecord> {
            val records = JSONObject(raw)
            require(records.getInt("version") == 1)
            val items = records.getJSONObject("records")
            return items.keys().asSequence().associateWith { id ->
                require(id.startsWith("favorite:") || id.startsWith("playlist:"))
                val item = items.getJSONObject(id)
                val value = item.optJSONObject("value")
                if (value != null && id.startsWith("playlist:")) {
                    require(id == "playlist:" + LocalPlaylists.decode(value).id)
                }
                if (value != null && id.startsWith("favorite:")) {
                    require(id == "favorite:" + JSONArray(songIdentity(value)).toString())
                }
                LibraryRecord(LibraryRevision(item.getLong("counter").also { require(it in 1 until Long.MAX_VALUE) },
                    UUID.fromString(item.getString("writer")).toString()), value?.toString())
            }
        }

        private fun encode(records: Map<String, LibraryRecord>): String {
            val items = JSONObject()
            records.forEach { (id, record) ->
                val encoded = JSONObject().put("counter", record.revision.counter).put("writer", record.revision.writer)
                    .put("value", record.value?.let(::JSONObject) ?: JSONObject.NULL)
                items.put(id, encoded)
            }
            return JSONObject().put("version", 1).put("records", items).toString()
        }
    }
}
