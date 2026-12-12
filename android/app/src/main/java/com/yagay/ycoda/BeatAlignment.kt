package com.yagay.ycoda

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sqrt

internal data class BeatGrid(val periodMs: Long, val phaseMs: Long)
internal data class BeatTransition(val startMs: Long, val incomingMs: Long)

internal object BeatAlignment {
    private const val frameMs = 10L
    private const val windowMs = 12_000L

    suspend fun plan(context: Context, first: Uri, second: Uri, duration: Long, fade: Long): BeatTransition? =
        withContext(Dispatchers.Default) {
            if (first.scheme !in localSchemes || second.scheme !in localSchemes) return@withContext null
            val tail = (duration - windowMs).coerceAtLeast(0)
            val outgoing = analyze(envelope(context, first, tail)) ?: return@withContext null
            val incoming = analyze(envelope(context, second, 0)) ?: return@withContext null
            if (abs(outgoing.periodMs - incoming.periodMs).toDouble() / outgoing.periodMs > 0.045) return@withContext null
            val nominal = duration - fade
            val phase = tail + outgoing.phaseMs
            val start = nominal - Math.floorMod(nominal - phase, outgoing.periodMs)
            if (start < tail || start < 0) return@withContext null
            BeatTransition(start, incoming.phaseMs)
        }

    fun analyze(energy: DoubleArray): BeatGrid? {
        if (energy.size < 600) return null
        val rise = DoubleArray(energy.size) { i ->
            if (i == 0) 0.0 else (energy[i] - energy[i - 1]).coerceAtLeast(0.0)
        }
        val power = rise.sumOf { it * it }
        if (power < 0.000001) return null
        fun score(lag: Int): Double {
            var cross = 0.0
            var a = 0.0
            var b = 0.0
            for (index in lag until rise.size) {
                cross += rise[index] * rise[index - lag]
                a += rise[index] * rise[index]
                b += rise[index - lag] * rise[index - lag]
            }
            return if (a > 0 && b > 0) cross / sqrt(a * b) else 0.0
        }
        val period = (32..92).maxBy { score(it) + 0.2 * score(it * 2) }
        if (score(period) < 0.24) return null
        val phase = DoubleArray(period)
        for (i in rise.indices) phase[i % period] += rise[i]
        val strongest = phase.indices.maxBy { phase[it] }
        if (phase[strongest] < phase.average() * 1.6) return null
        return BeatGrid(period * frameMs, strongest * frameMs)
    }

    private suspend fun envelope(context: Context, uri: Uri, startMs: Long): DoubleArray {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            val index = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return doubleArrayOf()
            val format = extractor.getTrackFormat(index)
            val duration = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) / 1000 else Long.MAX_VALUE
            val length = minOf(windowMs, (duration - startMs).coerceAtLeast(0))
            val count = (length / frameMs).toInt()
            if (count < 600) return doubleArrayOf()
            extractor.selectTrack(index)
            extractor.seekTo(startMs * 1000, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val decoder = MediaCodec.createDecoderByType(checkNotNull(format.getString(MediaFormat.KEY_MIME)))
            try {
                decoder.configure(format, null, null, 0)
                decoder.start()
                val output = DoubleArray(count)
                val samples = IntArray(count)
                decode(decoder, extractor, startMs, output, samples)
                return DoubleArray(count) { if (samples[it] > 0) sqrt(output[it] / samples[it]) else 0.0 }
            } finally { decoder.release() }
        } finally { extractor.release() }
    }

    private suspend fun decode(
        decoder: MediaCodec,
        extractor: MediaExtractor,
        start: Long,
        output: DoubleArray,
        samples: IntArray
    ) {
        val finishUs = (start + output.size * frameMs) * 1000
        val info = MediaCodec.BufferInfo()
        var ended = false
        var rate = 0
        var channels = 0
        var encoding = AudioFormat.ENCODING_PCM_16BIT
        val deadline = System.nanoTime() + 5_000_000_000L
        while (System.nanoTime() < deadline) {
            currentCoroutineContext().ensureActive()
            if (!ended) {
                val inputId = decoder.dequeueInputBuffer(5_000)
                if (inputId >= 0) {
                    val time = extractor.sampleTime
                    val length = if (time in 0 until finishUs + 300_000) {
                        extractor.readSampleData(checkNotNull(decoder.getInputBuffer(inputId)), 0)
                    } else -1
                    if (length < 0) {
                        decoder.queueInputBuffer(inputId, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        ended = true
                    } else {
                        decoder.queueInputBuffer(inputId, 0, length, time, 0)
                        extractor.advance()
                    }
                }
            }
            when (val result = decoder.dequeueOutputBuffer(info, 5_000)) {
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val format = decoder.outputFormat
                    rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    encoding = format.getInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                    require(encoding == AudioFormat.ENCODING_PCM_16BIT || encoding == AudioFormat.ENCODING_PCM_FLOAT)
                }
                else -> if (result >= 0) {
                    try {
                        val buffer = decoder.getOutputBuffer(result)
                        if (buffer != null && info.size > 0 && rate > 0 && channels > 0) {
                            buffer.order(ByteOrder.LITTLE_ENDIAN).position(info.offset)
                            buffer.limit(info.offset + info.size)
                            val bytes = if (encoding == AudioFormat.ENCODING_PCM_FLOAT) 4 else 2
                            val sampleBytes = bytes * channels
                            var index = 0L
                            while (buffer.remaining() >= sampleBytes) {
                                val time = info.presentationTimeUs + index++ * 1_000_000 / rate - start * 1000
                                val bin = (Math.floorDiv(time, frameMs * 1000)).toInt()
                                if (bin >= output.size) return
                                repeat(channels) {
                                    val value = if (bytes == 4) buffer.float.toDouble() else buffer.short / 32768.0
                                    if (bin >= 0 && value.isFinite()) {
                                        output[bin] += value * value
                                        samples[bin]++
                                    }
                                }
                            }
                        }
                    } finally { decoder.releaseOutputBuffer(result, false) }
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
            }
        }
    }

    private val localSchemes = setOf("file", "content")
}
