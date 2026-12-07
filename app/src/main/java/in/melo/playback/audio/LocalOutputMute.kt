/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.playback.audio

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.nio.ByteBuffer

/**
 * The one switch for silencing this phone's output without touching the player: the queue,
 * position, transport and track changes all carry on. It is not the player volume (crossfades,
 * the sleep timer and the speed notch all write that), not the system media volume, and not the
 * Discord bot's mute. Default off; the room session owns when it is on.
 */
object LocalOutputMute {
    private val state = MutableStateFlow(false)
    val muted: StateFlow<Boolean> = state.asStateFlow()
    fun set(muted: Boolean) { state.value = muted }
}

/**
 * Outermost sink of both decks. While [LocalOutputMute] is on, 16/24/32-bit and float PCM is
 * zeroed in place before any other stage sees it, so the ordinary path, the DSP chain and the
 * bit-perfect/USB outputs (which ignore the player volume) all get digital silence while their
 * clocks, buffers and position keep running. Non-PCM (passthrough) streams are not touched:
 * zeroing a bitstream would corrupt it.
 */
@OptIn(UnstableApi::class)
internal class MuteGateAudioSink(
    sink: AudioSink,
    private val muted: () -> Boolean = { LocalOutputMute.muted.value },
) : ForwardingAudioSink(sink) {
    private var pcm = true

    override fun configure(config: AudioSink.AudioSinkConfig) {
        pcm = config.format.pcmEncoding != androidx.media3.common.Format.NO_VALUE &&
            config.format.pcmEncoding != C.ENCODING_INVALID
        super.configure(config)
    }

    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        if (!muted() || !pcm || !buffer.hasRemaining()) return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
        if (!buffer.isReadOnly) {
            zero(buffer.duplicate())
            return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
        }
        // A read-only source cannot be cleared: hand over silence of the same length and advance by what was taken.
        val silence = ByteBuffer.allocateDirect(buffer.remaining())
        val handled = super.handleBuffer(silence, presentationTimeUs, encodedAccessUnitCount)
        buffer.position(buffer.position() + silence.position())
        return handled
    }

    private fun zero(view: ByteBuffer) {
        while (view.hasRemaining()) {
            val n = minOf(view.remaining(), ZEROS.size)
            view.put(ZEROS, 0, n)
        }
    }

    private companion object { val ZEROS = ByteArray(4096) }
}
