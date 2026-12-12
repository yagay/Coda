package com.yagay.ycoda
import org.junit.Assert.*
import org.junit.Test
class LyricsTest {
    @Test fun timestampAndRepeat() {
        val lines = Lyrics.parseLrc("[00:01.2][00:03.045]Hello\n[00:02]World")
        assertEquals(listOf(1200L, 2000L, 3045L), lines.map { it.timeMs })
        assertEquals(1, Lyrics.active(lines, 2500))
    }
}
