package com.yagay.ycoda
import org.junit.Assert.*
import org.junit.Test
class LyricsTest {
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
