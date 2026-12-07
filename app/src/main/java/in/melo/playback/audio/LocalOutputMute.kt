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
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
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

    private val guarded = MutableStateFlow(false)
    /** A room session is open, so a mute may be asked for at any moment (see [MuteGateAudioSink]). */
    val armed: StateFlow<Boolean> = guarded.asStateFlow()
    fun arm(armed: Boolean) { guarded.value = armed }
}

/**
 * Outermost sink of both decks. While [LocalOutputMute] is on, 16/24/32-bit and float PCM is
 * zeroed before any other stage sees it, so the ordinary path, the DSP chain and the bit-perfect/USB
 * outputs (which ignore the player volume) all get digital silence while their clocks, buffers and
 * position keep running.
 *
 * Encoded audio cannot be silenced here: zeroing a bitstream corrupts it and dropping it stalls the
 * position. Media3 sends a format down as a bitstream only when `supportsFormat` says the sink can
 * carry it (MediaCodecAudioRenderer.getDecoderInfos), and decides once per track. So while a room
 * session is open ([LocalOutputMute.armed]) a non-PCM format is reported unsupported: the renderer then
 * uses a codec decoder and the sink only ever sees PCM, which this gate can silence at any moment
 * without a seek or rebuild. Outside a room nothing changes.
 *
 * Media3 sinks expect the same buffer back after backpressure, so a read-only source (what MediaCodec
 * hands over) is answered with one silent stand-in that is kept until the sink has taken all of it.
 */
@OptIn(UnstableApi::class)
internal class MuteGateAudioSink(
    sink: AudioSink,
    private val muted: () -> Boolean = { LocalOutputMute.muted.value },
    private val armed: () -> Boolean = { LocalOutputMute.armed.value },
) : ForwardingAudioSink(sink) {
    private var pcm = true

    /** The silent stand-in for the read-only buffer still being written, and what it covers. */
    private var silence: ByteBuffer? = null
    private var silenceFor: ByteBuffer? = null

    override fun supportsFormat(format: Format): Boolean =
        !refuses(format) && super.supportsFormat(format)

    override fun getFormatSupport(format: Format): Int =
        if (refuses(format)) AudioSink.SINK_FORMAT_UNSUPPORTED else super.getFormatSupport(format)

    private fun refuses(format: Format): Boolean {
        val mime = format.sampleMimeType
        return armed() && mime != null && mime != MimeTypes.AUDIO_RAW
    }

    override fun configure(config: AudioSink.AudioSinkConfig) {
        pcm = config.format.pcmEncoding != Format.NO_VALUE && config.format.pcmEncoding != C.ENCODING_INVALID
        forget()
        super.configure(config)
    }

    override fun flush() { forget(); super.flush() }
    override fun reset() { forget(); super.reset() }

    private fun forget() { silence = null; silenceFor = null }

    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        val retry = silenceFor === buffer
        if (!retry && (!muted() || !pcm || !buffer.hasRemaining())) {
            return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
        }
        if (!retry && !buffer.isReadOnly) {
            zero(buffer.duplicate())
            return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
        }
        // A read-only source cannot be cleared. Once started, a stand-in is finished even if the switch
        // goes off meanwhile: the sink must see one buffer until it has taken all of it.
        val stand = if (retry) silence!! else ByteBuffer.allocateDirect(buffer.remaining()).also { silence = it; silenceFor = buffer }
        val before = stand.position()
        val handled = super.handleBuffer(stand, presentationTimeUs, encodedAccessUnitCount)
        buffer.position(buffer.position() + (stand.position() - before))
        if (handled) forget()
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
