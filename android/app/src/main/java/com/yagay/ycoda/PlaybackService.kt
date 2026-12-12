package com.yagay.ycoda

import android.app.PendingIntent
import android.content.Intent
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionError
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class PlaybackService : MediaLibraryService() {
    private var session: MediaLibrarySession? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val downloads by lazy { MusicDownloads(applicationContext) }
    private var autoMix: FixedAutoMix? = null
    override fun onCreate() {
        super.onCreate()
        val player = ExoPlayer.Builder(this).build()
        player.setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
        player.setHandleAudioBecomingNoisy(true)
        autoMix = FixedAutoMix(applicationContext, player)
        val intent = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        session = MediaLibrarySession.Builder(this, player, LibraryCallback()).setSessionActivity(intent).build()
    }
    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaLibrarySession? =
        session.takeIf { canControl(controllerInfo) }

    private fun canControl(controller: MediaSession.ControllerInfo): Boolean =
        controller.uid == applicationInfo.uid || controller.isTrusted

    override fun onDestroy() {
        scope.cancel()
        autoMix?.release()
        autoMix = null
        session?.let { it.player.release(); it.release() }
        session = null
        super.onDestroy()
    }

    private inner class LibraryCallback : MediaLibrarySession.Callback {
        override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult =
            if (canControl(controller)) super.onConnect(session, controller) else MediaSession.ConnectionResult.reject()

        override fun onGetLibraryRoot(
            session: MediaLibrarySession, browser: MediaSession.ControllerInfo, params: LibraryParams?
        ): ListenableFuture<LibraryResult<MediaItem>> =
            Futures.immediateFuture(LibraryResult.ofItem(ROOT, params))

        override fun onGetItem(
            session: MediaLibrarySession, browser: MediaSession.ControllerInfo, mediaId: String
        ): ListenableFuture<LibraryResult<MediaItem>> = inLibrary {
            val item = if (mediaId == ROOT.mediaId) ROOT else offlineItems().firstOrNull { it.mediaId == mediaId }
            if (item == null) LibraryResult.ofError(SessionError.ERROR_BAD_VALUE) else LibraryResult.ofItem(item, null)
        }

        override fun onGetChildren(
            session: MediaLibrarySession, browser: MediaSession.ControllerInfo, parentId: String,
            page: Int, pageSize: Int, params: LibraryParams?
        ): ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = inLibrary {
            if (parentId != ROOT.mediaId || page < 0 || pageSize <= 0) LibraryResult.ofError(SessionError.ERROR_BAD_VALUE)
            else {
                val tracks = offlineItems()
                val offset = (page.toLong() * pageSize).coerceAtMost(tracks.size.toLong()).toInt()
                LibraryResult.ofItemList(tracks.drop(offset).take(pageSize), params)
            }
        }

        override fun onAddMediaItems(
            mediaSession: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: MutableList<MediaItem>
        ): ListenableFuture<MutableList<MediaItem>> {
            if (controller.uid == applicationInfo.uid && mediaItems.all { it.localConfiguration != null }) {
                return Futures.immediateFuture(mediaItems)
            }
            return inLibrary {
                val allowedItems = offlineItems().associateBy { it.mediaId }
                mediaItems.mapNotNull { allowedItems[it.mediaId] }.toMutableList()
            }
        }
    }

    private fun offlineItems(): List<MediaItem> = downloads.read().mapNotNull { entry ->
        val uri = entry.uri ?: return@mapNotNull null
        MediaItem.Builder().setMediaId("download:${entry.id}").setUri(uri)
            .setMediaMetadata(MediaMetadata.Builder().setTitle(entry.song.optString("title"))
                .setIsBrowsable(false).setIsPlayable(true).build()).build()
    }

    private fun <T> inLibrary(read: () -> T): ListenableFuture<T> {
        val result = SettableFuture.create<T>()
        val job = scope.launch {
            try { result.set(read()) } catch (error: Exception) { result.setException(error) }
        }
        job.invokeOnCompletion { cause -> if (cause != null) result.cancel(false) }
        return result
    }

    private companion object {
        val ROOT: MediaItem = MediaItem.Builder().setMediaId("ycoda.downloads")
            .setMediaMetadata(MediaMetadata.Builder().setTitle("YCoda 下载")
                .setIsBrowsable(true).setIsPlayable(false).build()).build()
    }
}
