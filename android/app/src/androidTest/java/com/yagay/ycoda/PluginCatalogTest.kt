package com.yagay.ycoda

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginCatalogTest {
    @Test fun derivesSameRepositoryMirrorAndIndex() {
        val url = "https://cdn.jsdelivr.net/gh/GJY1026/coda-plugins@main/plugins/qq.codaplugin"
        assertEquals("https://raw.githubusercontent.com/GJY1026/coda-plugins/main/plugins/qq.codaplugin", PluginCatalog.githubMirror(url))
        val catalog = PluginCatalog.parse("""{"name":"test","plugins":[{"id":"qq","version":"1.0.1","url":"$url","sha256":"${"a".repeat(64)}"}]}""")
        assertEquals("https://raw.githubusercontent.com/GJY1026/coda-plugins/main/index.json", PluginCatalog.refreshAddress(catalog))
    }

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
