package com.yagay.ycoda

data class LyricLine(val timeMs: Long, val text: String)
object Lyrics {
    private val stamp = Regex("\\[(\\d{1,3}):(\\d{2})(?:[.:](\\d{1,3}))?]")
    fun parseLrc(input: String): List<LyricLine> = input.lineSequence().flatMap { line ->
        val text = stamp.replace(line, "").trim()
        stamp.findAll(line).map { m ->
            val fraction = m.groupValues[3].padEnd(3, '0').ifEmpty { "000" }.toLong()
            LyricLine(m.groupValues[1].toLong() * 60_000 + m.groupValues[2].toLong() * 1000 + fraction, text)
        }
    }.filter { it.text.isNotBlank() }.sortedBy { it.timeMs }.toList()
    fun active(lines: List<LyricLine>, position: Long): Int = lines.indexOfLast { it.timeMs <= position }
}
