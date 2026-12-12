package com.yagay.ycoda

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PluginDomainsTest {
    @Test fun originalCodaRules() {
        assertTrue(PluginDomains.valid("*"))
        assertTrue(PluginDomains.valid("*.example.com"))
        assertFalse(PluginDomains.valid("https://example.com"))
        assertFalse(PluginDomains.valid("example.com:80"))
        assertTrue(PluginDomains.allows(listOf("*"), "music.example.com"))
        assertTrue(PluginDomains.allows(listOf("*.example.com"), "example.com"))
        assertTrue(PluginDomains.allows(listOf("*.EXAMPLE.com"), "api.example.com"))
        assertFalse(PluginDomains.allows(listOf("*.example.com"), "evil-example.com"))
        assertFalse(PluginDomains.allows(listOf("*.example.com"), "example.com.evil.org"))
        assertFalse(PluginDomains.allows(listOf("example.com"), "api.example.com"))
        assertFalse(PluginDomains.allows(emptyList(), "example.com"))
    }
}
