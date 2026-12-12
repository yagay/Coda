package com.yagay.ycoda

data class LyricWord(val startMs: Long, val endMs: Long, val text: String)

data class LyricLine(
    val timeMs: Long,
    val text: String,
    val words: List<LyricWord> = emptyList(),
    val translation: String? = null,
    val romanization: String? = null
)

object Lyrics {
    private val yrcLine = Regex("^\\[(\\d{1,12}),\\d{1,12}](.*)$")
    private val yrcWord = Regex("\\((\\d{1,12}),(\\d{1,12}),\\d+\\)")
    private val krcWord = Regex("<(\\d{1,12}),(\\d{1,12}),\\d+>")
    private val qrcWord = Regex("([^()]*)\\((\\d{1,12}),(\\d{1,12})\\)")
    private val lrcxWord = Regex("<(-?\\d{1,12}),(-?\\d{1,12})>([^<]*)")
    private val stamp = Regex("\\[(\\d{1,3}):(\\d{2})(?:[.:](\\d{1,3}))?]")

    fun parse(
        lrc: String, format: String, timed: String,
        translation: String = "", romanization: String = ""
    ): List<LyricLine> {
        val factors = if (format == "lrcx") PluginLyrics.factors(timed) else 0
        val timedLines = timed.lineSequence().mapNotNull { line ->
            when (format) {
                "yrc" -> parsePrefixTimedLine(line, yrcWord, false)
                "krc" -> parsePrefixTimedLine(line, krcWord, true)
                "qrc" -> parseQrcLine(line)
                "lrcx" -> parseLrcxLine(line, factors)
                else -> null
            }
        }.sortedBy { it.timeMs }.toList()
        val lines = timedLines.ifEmpty { parseLrc(lrc) }
        if (translation.isBlank() && romanization.isBlank()) return lines
        val translated = parseLrc(translation).associateBy { it.timeMs }
        val romanized = parseLrc(romanization).associateBy { it.timeMs }
        return lines.map { it.copy(translation = translated[it.timeMs]?.text, romanization = romanized[it.timeMs]?.text) }
    }

    private fun parsePrefixTimedLine(raw: String, wordPattern: Regex, relative: Boolean): LyricLine? {
        val line = yrcLine.matchEntire(raw.trimStart()) ?: return null
        val (start, payload) = line.destructured
        val offset = if (relative) start.toLong() else 0L
        val markers = wordPattern.findAll(payload).toList()
        if (markers.firstOrNull()?.range?.first != 0) return null
        val words = markers.mapIndexed { index, marker ->
            val wordStart = marker.groupValues[1].toLong() + offset
            val duration = marker.groupValues[2].toLong()
            val textEnd = markers.getOrNull(index + 1)?.range?.first ?: payload.length
            LyricWord(wordStart, wordStart + duration, payload.substring(marker.range.last + 1, textEnd))
        }
        val text = words.joinToString("") { it.text }
        return LyricLine(start.toLong(), text, words).takeIf { text.isNotBlank() }
    }

    private fun parseQrcLine(raw: String): LyricLine? {
        val line = yrcLine.matchEntire(raw.trimStart()) ?: return null
        val (start, payload) = line.destructured
        val words = qrcWord.findAll(payload).map { match ->
            val (text, time, duration) = match.destructured
            val wordStart = time.toLong()
            LyricWord(wordStart, wordStart + duration.toLong(), text)
        }.toList()
        return LyricLine(start.toLong(), words.joinToString("") { it.text }, words).takeIf { it.text.isNotBlank() }
    }

    private fun parseLrcxLine(raw: String, factors: Int): LyricLine? {
        val text = raw.trimStart()
        val marker = stamp.find(text)?.takeIf { it.range.first == 0 } ?: return null
        val start = timestamp(marker)
        val content = text.substring(marker.range.last + 1)
        val markers = lrcxWord.findAll(content).toList()
        val words = markers.map { match ->
            val (a, b, value) = match.destructured
            val (offset, duration) = PluginLyrics.timing(a.toLong(), b.toLong(), factors) ?: return null
            LyricWord(start + offset, start + offset + duration, value)
        }.toList()
        val plain = if (words.isEmpty()) content else words.joinToString("") { it.text }
        return LyricLine(start, plain, words).takeIf { plain.isNotBlank() }
    }

    fun parseLrc(input: String): List<LyricLine> = input.lineSequence().flatMap { line ->
        val text = stamp.replace(line, "").trim()
        stamp.findAll(line).map { m ->
            LyricLine(timestamp(m), text)
        }
    }.filter { it.text.isNotBlank() }.sortedBy { it.timeMs }.toList()
    private fun timestamp(match: MatchResult): Long = match.groupValues[1].toLong() * 60_000 +
        match.groupValues[2].toLong() * 1000 + match.groupValues[3].padEnd(3, '0').toLong()
    fun active(lines: List<LyricLine>, position: Long): Int = lines.indexOfLast { it.timeMs <= position }
}
