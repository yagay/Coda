package com.yagay.ycoda

data class LyricWord(val startMs: Long, val endMs: Long, val text: String)

data class LyricLine(val timeMs: Long, val text: String, val words: List<LyricWord> = emptyList())

object Lyrics {
    private val yrcLine = Regex("^\\[(\\d{1,12}),\\d{1,12}](.*)$")
    private val yrcWord = Regex("\\((\\d{1,12}),(\\d{1,12}),\\d+\\)")
    private val stamp = Regex("\\[(\\d{1,3}):(\\d{2})(?:[.:](\\d{1,3}))?]")

    fun parse(lrc: String, format: String, timed: String): List<LyricLine> {
        if (format != "yrc") return parseLrc(lrc)
        return timed.lineSequence().mapNotNull(::parseYrcLine).sortedBy { it.timeMs }
            .toList().ifEmpty { parseLrc(lrc) }
    }

    private fun parseYrcLine(raw: String): LyricLine? {
        val line = yrcLine.matchEntire(raw.trimStart()) ?: return null
        val (start, payload) = line.destructured
        val markers = yrcWord.findAll(payload).toList()
        if (markers.firstOrNull()?.range?.first != 0) return null
        val words = markers.mapIndexed { index, marker ->
            val wordStart = marker.groupValues[1].toLong()
            val duration = marker.groupValues[2].toLong()
            val textEnd = markers.getOrNull(index + 1)?.range?.first ?: payload.length
            LyricWord(wordStart, wordStart + duration, payload.substring(marker.range.last + 1, textEnd))
        }
        val text = words.joinToString("") { it.text }
        return LyricLine(start.toLong(), text, words).takeIf { text.isNotBlank() }
    }

    fun parseLrc(input: String): List<LyricLine> = input.lineSequence().flatMap { line ->
        val text = stamp.replace(line, "").trim()
        stamp.findAll(line).map { m ->
            val fraction = m.groupValues[3].padEnd(3, '0').ifEmpty { "000" }.toLong()
            LyricLine(m.groupValues[1].toLong() * 60_000 + m.groupValues[2].toLong() * 1000 + fraction, text)
        }
    }.filter { it.text.isNotBlank() }.sortedBy { it.timeMs }.toList()
    fun active(lines: List<LyricLine>, position: Long): Int = lines.indexOfLast { it.timeMs <= position }
}
