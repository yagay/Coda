package com.yagay.ycoda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LibrarySyncTest {
    @Test fun concurrentChangesToDifferentRecordsArePreserved() {
        val known = mapOf("playlist:old" to LibraryRecord(LibraryRevision(3, "first"), "{}"))
        val remote = mapOf("playlist:other" to LibraryRecord(LibraryRevision(10, "second"), "{other}"))
        val merged = LibrarySync.merge("first", known, mapOf("playlist:old" to "{edited}"), listOf(remote))
        assertEquals(LibraryRecord(LibraryRevision(11, "first"), "{edited}"), merged["playlist:old"])
        assertEquals(remote["playlist:other"], merged["playlist:other"])
    }

    @Test fun deletionOutranksAnOlderCopyAndIsNotRepublishedAsAnEdit() {
        val id = "playlist:old"
        val old = mapOf(id to LibraryRecord(LibraryRevision(4, "first"), "{}"))
        val removed = LibrarySync.merge("first", old, emptyMap(), emptyList())
        val merged = LibrarySync.merge("second", old, mapOf(id to "{}"), listOf(removed))
        assertEquals(LibraryRevision(5, "first"), merged[id]?.revision)
        assertNull(merged[id]?.value)
    }
}
