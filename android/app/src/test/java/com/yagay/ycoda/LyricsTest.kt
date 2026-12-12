package com.yagay.ycoda
import org.junit.Assert.*
import org.junit.Test
class LyricsTest {
    @Test fun decodesEncryptedQrcContainer() {
        val encrypted = "c90db2e3f6940a43538b45865eb6753863c981f936a71a093b450246d48b65f03f3563cd2daf49511f3052eb44bdd024cd1c7b08157114e62f524e43922710766c18f2fdd7afe50503d97a83d07a64df"
        val decoded = PluginLyrics.decrypt("qrc", encrypted)
        assertEquals("[1000,900]One (1000,300)two(1350,550)&", decoded)
        assertEquals("One two", Lyrics.parse("", "qrc", decoded).single().text)
    }
    @Test fun supportsKrcQrcAndLrcxWordTimings() {
        val krc = Lyrics.parse("", "krc", "[1000,900]<0,300,0>One <350,550,0>two").single()
        assertEquals(listOf(1000L, 1350L), krc.words.map { it.startMs })
        val qrc = Lyrics.parse("", "qrc", "[1000,900]One (1000,300)two(1350,550)").single()
        assertEquals(krc.words, qrc.words)
        val lrcx = Lyrics.parse("", "lrcx", "[00:01.00]<300,-300>One", "[00:01.00]一").single()
        assertEquals(LyricWord(1000, 1300, "One"), lrcx.words.single())
        assertEquals("一", lrcx.translation)
    }
    @Test fun timedWordsUseAbsoluteMillisecondsAndPreserveSpaces() {
        val line = Lyrics.parse("[00:01]Fallback", "yrc", "[1000,900](1000,300,0)Hello (1400,500,0)world").single()
        assertEquals("Hello world", line.text)
        assertEquals(listOf(1000L, 1400L), line.words.map { it.startMs })
        assertEquals(listOf(1300L, 1900L), line.words.map { it.endMs })
    }

    @Test fun unsupportedAndInvalidTimedLyricsKeepLrc() {
        val fallback = Lyrics.parseLrc("[00:02]Fallback")
        assertEquals(fallback, Lyrics.parse("[00:02]Fallback", "qrc", "unsupported"))
        assertEquals(fallback, Lyrics.parse("[00:02]Fallback", "yrc", "[1000,900]invalid"))
    }

    @Test fun timestampAndRepeat() {
        val lines = Lyrics.parseLrc("[00:01.2][00:03.045]Hello\n[00:02]World")
        assertEquals(listOf(1200L, 2000L, 3045L), lines.map { it.timeMs })
        assertEquals(1, Lyrics.active(lines, 2500))
    }
}
