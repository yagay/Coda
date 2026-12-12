package com.yagay.ycoda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginCatalogTest {
    @Test fun acceptsOriginalIndexFormatAndRejectsUnsafeEntries() {
        val hash = "a".repeat(64)
        val json = """{"name":"测试","plugins":[{"id":"example","name":"Example","version":"1.0.0","description":"test","url":"https://example.com/example.codaplugin","sha256":"$hash"}]}"""
        val parsed = PluginCatalog.parse(json)
        assertEquals("example", parsed.entries.single().id)
        assertEquals(hash, parsed.entries.single().sha256)
        assertTrue(runCatching { PluginCatalog.parse(json.replace("https://", "http://")) }.isFailure)
        assertTrue(runCatching { PluginCatalog.parse(json.replace(hash, "bad")) }.isFailure)
    }
}
