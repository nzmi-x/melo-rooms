/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.rooms

import android.content.ComponentName
import android.content.Context
import android.os.Looper
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import `in`.melo.playback.MeloPlaybackService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * The room's view of the player, through a [MediaController] on the existing playback
 * session (the same route the app's own player uses), so the service needs no changes.
 *
 * The controller is built on the main thread and awaited; a failure is kept as the link's
 * reason (see [link]) and connecting is retried rather than given up for the session. Changes
 * are read two ways at once, the listener and a 1 s poll, merged by [PlayerEventSource].
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class MediaControllerRoomPlayer(context: Context) : RoomMediaPlayer, AutoCloseable {
    private val app = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val linker = ControllerLinker(scope) { connectOnMain() }

    override val link: StateFlow<LinkStatus> get() = linker.status
    private val controller: MediaController? get() = linker.controller.value

    private class Pending(val track: ResolvedTrack, val startMs: Long, val play: Boolean, val at: Long)
    private var pending: Pending? = null

    init {
        linker.ensure()
        // A load asked for before the session was there happens as soon as it is.
        scope.launch {
            linker.controller.filterNotNull().collect { c ->
                pending?.let { p ->
                    pending = null
                    val late = if (p.play) System.currentTimeMillis() - p.at else 0L
                    start(c, p.track, p.startMs + late, p.play)
                }
            }
        }
    }

    private suspend fun connectOnMain(): MediaController = withContext(Dispatchers.Main) {
        val token = SessionToken(app, ComponentName(app, MeloPlaybackService::class.java))
        val future = MediaController.Builder(app, token)
            .setApplicationLooper(Looper.getMainLooper())
            .setListener(object : MediaController.Listener {
                override fun onDisconnected(controller: MediaController) { linker.lost("playback session disconnected") }
            })
            .buildAsync()
        suspendCancellableCoroutine { cont ->
            future.addListener({
                try { cont.resume(future.get()) } catch (e: Throwable) { cont.resumeWithException(if (e is java.util.concurrent.ExecutionException) e.cause ?: e else e) }
            }, ContextCompat.getMainExecutor(app))
            cont.invokeOnCancellation { future.cancel(false) }
        }
    }

    override fun currentPositionMs(): Long? = controller?.takeIf { it.currentMediaItem != null }?.currentPosition
    override fun isBuffering(): Boolean = controller?.playbackState == Player.STATE_BUFFERING
    override fun seekToMs(positionMs: Long) { val c = controller; if (c == null) linker.ensure() else c.seekTo(positionMs) }
    override fun setSpeed(speed: Float) { controller?.playbackParameters = PlaybackParameters(speed) }

    override fun load(track: ResolvedTrack, startMs: Long, play: Boolean) {
        val c = controller
        if (c == null) { pending = Pending(track, startMs, play, System.currentTimeMillis()); linker.ensure(); return }
        start(c, track, startMs, play)
    }

    private fun start(c: MediaController, track: ResolvedTrack, startMs: Long, play: Boolean) {
        // The same item a normal queue entry becomes, so the service plays it down the add-on path.
        val music = RoomMedia.musicOf(track)
        c.setMediaItem(`in`.melo.playback.playableItem(app, music), startMs.coerceAtLeast(0))
        c.prepare()
        c.playWhenReady = play
    }

    override fun setPlaying(playing: Boolean) { val c = controller; if (c == null) linker.ensure() else c.playWhenReady = playing }
    override fun isPlaying(): Boolean = controller?.playWhenReady == true
    override fun currentMediaId(): String? = controller?.currentMediaItem?.mediaId

    /**
     * The app-wide player's own changes (taps in Home or Search, the mini player, next and
     * previous, queue edits), whichever screen made them: this controller sees the one service player.
     */
    override val events: Flow<LocalEvent> = channelFlow {
        linker.ensure()
        val source = PlayerEventSource()
        linker.controller.filterNotNull().collectLatest { c ->
            val listener = object : Player.Listener {
                private fun emit(e: LocalEvent) { source.fromListener(e, System.currentTimeMillis())?.let { trySend(it) } }
                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    if (mediaItem == null || reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT) return
                    emit(LocalEvent.ItemStarted(trackOf(mediaItem)))
                }
                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) { emit(LocalEvent.Playing(playWhenReady)) }
                override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
                    if (reason == Player.DISCONTINUITY_REASON_SEEK) emit(LocalEvent.Seeked(new.positionMs))
                }
                override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) {
                    if (reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED) emit(LocalEvent.QueueChanged(queueOf(c), c.currentMediaItem?.mediaId))
                }
            }
            c.addListener(listener)
            try {
                source.poll(snapshot(c), System.currentTimeMillis()) // first sight: what is already playing is not "started"
                while (true) {
                    delay(PlayerEventSource.POLL_INTERVAL_MS)
                    source.poll(snapshot(c), System.currentTimeMillis()).forEach { trySend(it) }
                }
            } finally {
                c.removeListener(listener)
            }
        }
    }

    private fun queueOf(c: MediaController) = List(c.mediaItemCount) { trackOf(c.getMediaItemAt(it)) }

    private fun snapshot(c: MediaController) = PlayerSnapshot(
        track = c.currentMediaItem?.let(::trackOf),
        playWhenReady = c.playWhenReady,
        positionMs = c.currentPosition,
        queue = queueOf(c),
    )

    private fun trackOf(item: MediaItem) = LocalTrack(
        mediaId = item.mediaId,
        title = item.mediaMetadata.title?.toString().orEmpty(),
        artist = item.mediaMetadata.artist?.toString().orEmpty(),
        album = item.mediaMetadata.extras?.getString("album").orEmpty(),
        durationMs = item.mediaMetadata.extras?.getInt("duration")?.toLong() ?: item.mediaMetadata.durationMs ?: 0L,
    )

    override fun close() {
        linker.controller.value?.release()
        linker.stop(); scope.cancel()
    }
}

/** How a resolved room track becomes the app's own track model, before [playableItem] builds the item. */
object RoomMedia {
    fun musicOf(track: ResolvedTrack) = `in`.melo.data.Music(
        id = track.mediaId, title = track.title, subtitle = track.artist, kind = `in`.melo.data.MusicKind.Track,
        imageUrl = track.coverUrl, durationMs = track.durationMs.toInt(), album = track.album,
    )
}
