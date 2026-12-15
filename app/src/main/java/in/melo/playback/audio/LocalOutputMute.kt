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
 * Together room's playback. Default off; [in.melo.together.TogetherMute] owns when it is on.
 */
object LocalOutputMute {
    private val state = MutableStateFlow(false)
    val muted: StateFlow<Boolean> = state.asStateFlow()

    /** Returns what the switch really is now: it is refused while an encoded stream plays, which cannot be silenced. */
    @Synchronized fun set(muted: Boolean): Boolean {
        val on = muted && owners.isEmpty()
        state.value = on
        return on
    }

    private val guarded = MutableStateFlow(false)
    /** A Together room is open, so a mute may be asked for at any moment (see [MuteGateAudioSink]). */
    val armed: StateFlow<Boolean> = guarded.asStateFlow()
    fun arm(armed: Boolean) { guarded.value = armed }

    private val owners = HashSet<Any>() // sinks carrying an encoded stream; guarded by this
    private val encodedState = MutableStateFlow(false)
    /** Some deck is carrying an encoded stream (passthrough or offload), which the gate cannot silence. */
    val encoded: StateFlow<Boolean> = encodedState.asStateFlow()
    fun hasEncoded(): Boolean = encodedState.value

    /** A sink says whether the stream it now carries is encoded. One that starts while muted ends the mute: it cannot be held. */
    @Synchronized fun noteEncoded(owner: Any, encoded: Boolean) {
        if (encoded) owners += owner else owners -= owner
        encodedState.value = owners.isNotEmpty()
        if (encoded) state.value = false
    }

    /** Clears every flag; the process-wide state would otherwise leak between tests. */
    @Synchronized internal fun resetForTest() {
        owners.clear(); encodedState.value = false; state.value = false; guarded.value = false
    }

    /** True when a room was entered while a bitstream plays: only a new renderer renegotiates it as PCM. */
    fun needsPcmHandoff(): Boolean = guarded.value && encodedState.value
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
 * is open ([LocalOutputMute.armed]) a non-PCM format is reported unsupported: the renderer then
 * uses a codec decoder and the sink only ever sees PCM, which this gate can silence at any moment
 * without a seek or rebuild. Outside a room nothing changes.
 *
 * Media3 sinks expect the same buffer back after backpressure, so a read-only source (what MediaCodec
 * hands over) is answered with one silent stand-in that is kept until the sink has taken all of it.
 *
 * A stream that is already encoded when the room is entered (negotiated before this gate could refuse it) is
 * reported through [LocalOutputMute.encoded]: the mute is refused for it, and the service rebuilds the decks
 * once, through its existing output rebuild, so the session continues as PCM.
 */
@OptIn(UnstableApi::class)
internal class MuteGateAudioSink(
    sink: AudioSink,
    private val muted: () -> Boolean = { LocalOutputMute.muted.value },
    private val armed: () -> Boolean = { LocalOutputMute.armed.value },
) : ForwardingAudioSink(sink) {
    private var pcm = true
    private var pcmEncoding: Int = C.ENCODING_PCM_16BIT

    /** The original buffer the sink has been handed and not yet taken whole: it must keep coming back as that instance. */
    private var forwarded: ByteBuffer? = null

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
        pcmEncoding = config.format.pcmEncoding
        pcm = config.format.pcmEncoding != Format.NO_VALUE && config.format.pcmEncoding != C.ENCODING_INVALID
        forget()
        LocalOutputMute.noteEncoded(this, !pcm)
        super.configure(config)
    }

    override fun flush() { forget(); super.flush() }
    override fun reset() { forget(); LocalOutputMute.noteEncoded(this, false); super.reset() }
    override fun release() { forget(); LocalOutputMute.noteEncoded(this, false); super.release() }

    private fun forget() { silence = null; silenceFor = null; forwarded = null }

    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        // A stand-in already started is finished even if the switch goes off meanwhile.
        if (silenceFor === buffer) return standIn(buffer, presentationTimeUs, encodedAccessUnitCount)
        if (!pcm || !muted() || !buffer.hasRemaining()) return forward(buffer, presentationTimeUs, encodedAccessUnitCount)
        if (!buffer.isReadOnly) {
            zero(buffer.duplicate())
            return forward(buffer, presentationTimeUs, encodedAccessUnitCount)
        }
        // A read-only source cannot be cleared. If the sink is part-way through this very buffer (it was
        // forwarded before the mute), the same instance has to carry on: its remainder, at most one decoder
        // buffer, is heard, and the next buffer is silent.
        if (forwarded === buffer) return forward(buffer, presentationTimeUs, encodedAccessUnitCount)
        return standIn(buffer, presentationTimeUs, encodedAccessUnitCount)
    }

    private fun forward(buffer: ByteBuffer, presentationTimeUs: Long, count: Int): Boolean {
        val handled = super.handleBuffer(buffer, presentationTimeUs, count)
        forwarded = if (handled) null else buffer
        return handled
    }

    private fun standIn(buffer: ByteBuffer, presentationTimeUs: Long, count: Int): Boolean {
        val stand = silence ?: ByteBuffer.allocateDirect(buffer.remaining()).also {
            val f = silenceFillByte(pcmEncoding); while (it.hasRemaining()) it.put(f); it.position(0)
            silence = it; silenceFor = buffer
        }
        val before = stand.position()
        val handled = super.handleBuffer(stand, presentationTimeUs, count)
        buffer.position(buffer.position() + (stand.position() - before))
        if (handled) forget()
        return handled
    }

    private fun zero(view: ByteBuffer) {
        val fill = silenceFillByte(pcmEncoding)
        if (fill == 0.toByte()) {
            while (view.hasRemaining()) {
                val n = minOf(view.remaining(), ZEROS.size)
                view.put(ZEROS, 0, n)
            }
        } else {
            while (view.hasRemaining()) view.put(fill)
        }
    }

    private companion object { val ZEROS = ByteArray(4096) }
}

/** Silence byte for a PCM encoding: 8-bit PCM is unsigned, so silence is 0x80; others are signed/float, silence 0x00. */
internal fun silenceFillByte(pcmEncoding: Int): Byte =
    if (pcmEncoding == C.ENCODING_PCM_8BIT) 0x80.toByte() else 0x00
