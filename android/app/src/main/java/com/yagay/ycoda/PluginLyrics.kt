package com.yagay.ycoda

import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.InflaterInputStream
import kotlin.math.abs

internal object PluginLyrics {
    private val factorTag = Regex("\\[kuwo:([0-7]+)]")
    private val key = "404761775e3274475136312dced26e69".hexToByteArray()

    fun factors(content: String): Int = factorTag.find(content)?.groupValues?.get(1)?.toIntOrNull(8) ?: 11

    fun timing(a: Long, b: Long, factors: Int): Pair<Long, Long>? {
        val start = factors / 10
        val duration = factors % 10
        if (start <= 0 || duration <= 0 || a !in inputRange || b !in inputRange) return null
        return abs((a + b) / (2L * start)) to abs((a - b) / (2L * duration))
    }

    fun decryptKrc(payload: String): String {
        val data = Base64.getDecoder().decode(payload)
        require(data.size in 5..4_000_000 && data.copyOfRange(0, 4).contentEquals("krc1".encodeToByteArray()))
        for (index in 4 until data.size) data[index] = (data[index].toInt() xor key[(index - 4) % key.size].toInt()).toByte()
        return InflaterInputStream(data.inputStream(4, data.size - 4)).use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                require(output.size() + count <= 4_000_000) { "歌词内容超过大小限制" }
                output.write(buffer, 0, count)
            }
            output.toByteArray().decodeToString(throwOnInvalidSequence = true)
        }
    }

    private val inputRange = -999_999_999_999L..999_999_999_999L
}
