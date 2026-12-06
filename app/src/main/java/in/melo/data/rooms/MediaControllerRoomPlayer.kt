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
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import `in`.melo.playback.MeloPlaybackService

/**
 * The room's view of the player, through a [MediaController] on the existing playback
 * session (the same route the app's own player uses), so the service needs no changes.
 * Call from the main thread.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class MediaControllerRoomPlayer(context: Context) : RoomMediaPlayer, AutoCloseable {
    private val app = context.applicationContext
    private val future = MediaController.Builder(
        context.applicationContext,
        SessionToken(context.applicationContext, ComponentName(context.applicationContext, MeloPlaybackService::class.java)),
    ).buildAsync()

    private val controller: MediaController? get() = if (future.isDone) runCatching { future.get() }.getOrNull() else null

    override fun currentPositionMs(): Long? = controller?.takeIf { it.currentMediaItem != null }?.currentPosition
    override fun isBuffering(): Boolean = controller?.playbackState == Player.STATE_BUFFERING
    override fun seekToMs(positionMs: Long) { controller?.seekTo(positionMs) }
    override fun setSpeed(speed: Float) { controller?.playbackParameters = PlaybackParameters(speed) }

    override fun load(track: ResolvedTrack, startMs: Long, play: Boolean) {
        val c = controller ?: return
        // The same item a normal queue entry becomes, so the service plays it down the add-on path.
        val music = RoomMedia.musicOf(track)
        c.setMediaItem(`in`.melo.playback.playableItem(app, music), startMs.coerceAtLeast(0))
        c.prepare()
        c.playWhenReady = play
    }

    override fun setPlaying(playing: Boolean) { controller?.playWhenReady = playing }
    override fun isPlaying(): Boolean = controller?.playWhenReady == true
    override fun currentMediaId(): String? = controller?.currentMediaItem?.mediaId

    override fun close() { MediaController.releaseFuture(future) }
}

/** How a resolved room track becomes the app's own track model, before [playableItem] builds the item. */
object RoomMedia {
    fun musicOf(track: ResolvedTrack) = `in`.melo.data.Music(
        id = track.mediaId, title = track.title, subtitle = track.artist, kind = `in`.melo.data.MusicKind.Track,
        imageUrl = track.coverUrl, durationMs = track.durationMs.toInt(), album = track.album,
    )
}
