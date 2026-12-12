package com.yagay.ycoda

import android.content.Context
import android.os.Handler
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

internal class FixedAutoMix(private val context: Context, private val main: ExoPlayer) : Player.Listener {
    private val prefs = context.getSharedPreferences("automix", Context.MODE_PRIVATE)
    private val handler = Handler(main.applicationLooper)
    private val analysisScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var prepared: MediaItem? = null
    private var next: ExoPlayer? = null
    private var from: MediaItem? = null
    private var startMs = -1L
    private var lastPosition = -1L
    private var baseVolume: Float? = null
    private var switching = false
    private var switchAt = 0L
    private var analysis: Job? = null
    private var transition: BeatTransition? = null
    private val update = object : Runnable {
        override fun run() {
            tick()
            handler.postDelayed(this, if (next != null) 40 else 200)
        }
    }

    init {
        main.addListener(this)
        handler.post(update)
    }

    fun release() {
        handler.removeCallbacks(update)
        main.removeListener(this)
        reset()
        analysisScope.cancel()
    }

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        if (!playWhenReady) reset()
    }

    override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
        if (!switching && (reason != Player.DISCONTINUITY_REASON_AUTO_TRANSITION || oldPosition.mediaItem != newPosition.mediaItem)) reset()
    }

    private fun tick() {
        if (switching) {
            if (!main.playWhenReady || main.playbackState == Player.STATE_READY ||
                android.os.SystemClock.elapsedRealtime() >= switchAt + 1_500) reset()
            return
        }
        val duration = main.duration
        val remaining = duration - main.currentPosition
        val targetIndex = main.nextMediaItemIndex
        val enabled = prefs.getBoolean("enabled", false)
        if (!enabled || !main.isPlaying || duration == C.TIME_UNSET || duration <= 0 ||
            targetIndex == C.INDEX_UNSET || targetIndex == main.currentMediaItemIndex ||
            main.playbackSpeed() != 1f || main.isPlayingAd) {
            if (next != null) reset()
            return
        }
        val fadeMs = (prefs.getInt("seconds", 8).coerceIn(3, 20) * 1000L).coerceAtMost(duration / 2)
        val smart = prefs.getBoolean("beatAlignment", true)
        val target = main.getMediaItemAt(targetIndex)
        if (remaining > fadeMs + (if (smart) 12_000 else 4_000) || remaining <= 0 || target.localConfiguration == null) {
            if (next != null) reset()
            return
        }
        if (target != prepared || main.currentMediaItem != from) {
            reset()
            from = main.currentMediaItem
            prepared = target
            next = ExoPlayer.Builder(context).build().apply {
                setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), false)
                volume = 0f
                setMediaItem(target)
                prepare()
            }
            if (smart) {
                val outgoing = from?.localConfiguration?.uri
                val incoming = target.localConfiguration?.uri
                if (outgoing != null && incoming != null) analysis = analysisScope.launch {
                    try {
                        val plan = BeatAlignment.plan(context, outgoing, incoming, duration, fadeMs)
                        if (plan != null && startMs < 0 && prepared == target && main.currentPosition <= plan.startMs) {
                            transition = plan
                            next?.seekTo(plan.incomingMs)
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // An unreadable or unsupported format uses the fixed fade.
                    }
                }
            }
        }
        val deck = next ?: return
        if (deck.playerError != null || deck.playbackState == Player.STATE_ENDED) {
            reset()
            return
        }
        val fadeStart = transition?.startMs ?: duration - fadeMs
        if (main.currentPosition < fadeStart || deck.playbackState != Player.STATE_READY) return
        if (!deck.playWhenReady) deck.play()
        if (!deck.isPlaying) {
            baseVolume?.let { main.volume = it }
            deck.volume = 0f
            startMs = -1L
            return
        }
        if (startMs < 0) {
            startMs = main.currentPosition
            lastPosition = startMs
            if (baseVolume == null) baseVolume = main.volume
        }
        val current = main.currentPosition
        if (current < lastPosition) {
            reset()
            return
        }
        lastPosition = current
        val progress = (current - startMs).toDouble() / (duration - startMs).coerceAtLeast(1)
        val (out, incoming) = fixedFade(progress)
        val volume = baseVolume ?: 1f
        main.volume = volume * out
        deck.volume = volume * incoming
        if (remaining <= 65 && deck.isPlaying) {
            switching = true
            switchAt = android.os.SystemClock.elapsedRealtime()
            main.seekTo(targetIndex, deck.currentPosition)
        }
    }

    private fun reset() {
        analysis?.cancel()
        analysis = null
        transition = null
        next?.release()
        next = null
        baseVolume?.let { main.volume = it }
        baseVolume = null
        prepared = null
        from = null
        startMs = -1L
        lastPosition = -1L
        switching = false
    }

    private fun Player.playbackSpeed(): Float = playbackParameters.speed
}

internal fun fixedFade(progress: Double): Pair<Float, Float> {
    val angle = progress.coerceIn(0.0, 1.0) * PI / 2
    return cos(angle).toFloat() to sin(angle).toFloat()
}
