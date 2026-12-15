/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.playback.audio.bitperfect

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import `in`.melo.playback.audio.LocalOutputMute
import `in`.melo.playback.audio.MuteGateAudioSink
import `in`.melo.playback.audio.silenceFillByte
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The local mute gate, at the sink: what each output path is handed while it is on and after it
 * is off. Doubles only (fake sinks, a fake DAC); the real decoder/AudioTrack chain is covered
 * separately on a device. Not covered: passthrough bitstreams (left untouched by design).
 */
@androidx.annotation.OptIn(UnstableApi::class)
class MuteGateAudioSinkTest {
    @After fun reset() = LocalOutputMute.resetForTest()

    private fun config(mime: String = MimeTypes.AUDIO_RAW, pcm: Int = C.ENCODING_PCM_16BIT) = AudioSink.AudioSinkConfig.Builder(
        Format.Builder().setSampleMimeType(mime).apply { if (pcm != Format.NO_VALUE) setPcmEncoding(pcm) }
            .setSampleRate(44100).setChannelCount(2).build(),
    ).build()

    private fun pcm(frames: Int, readOnly: Boolean = false): ByteBuffer {
        val b = ByteBuffer.allocateDirect(frames * 4).order(ByteOrder.LITTLE_ENDIAN)
        repeat(frames * 2) { b.putShort((1000 + it).toShort()) }
        b.flip()
        return if (readOnly) b.asReadOnlyBuffer() else b
    }

    /** Records the bytes each handleBuffer call was offered, and what it took. */
    private class Recording(val fake: FakeAudioSink = FakeAudioSink()) : ForwardingAudioSink(fake) {
        val offered = mutableListOf<ByteArray>()
        override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
            val copy = ByteArray(buffer.remaining()); buffer.duplicate().get(copy); offered += copy
            return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
        }
    }

    @Test fun offIsAPurePassThrough() {
        val rec = Recording(); val gate = MuteGateAudioSink(rec)
        gate.configure(config())
        val b = pcm(8); val expected = ByteArray(b.remaining()).also { b.duplicate().get(it) }
        assertTrue(gate.handleBuffer(b, 7L, 1))
        assertArrayEquals(expected, rec.offered.single())
        assertEquals(7L, rec.fake.lastPresentationTimeUs)
    }

    @Test fun onSendsSilenceWithTheSameLengthTimestampAndConsumption() {
        LocalOutputMute.set(true)
        val rec = Recording(); val gate = MuteGateAudioSink(rec)
        gate.configure(config())
        val b = pcm(8)
        assertTrue(gate.handleBuffer(b, 42L, 1))
        assertEquals(32, rec.offered.single().size)
        assertTrue(rec.offered.single().all { it == 0.toByte() })
        assertFalse("consumed like a normal write", b.hasRemaining())
        assertEquals(42L, rec.fake.lastPresentationTimeUs)
    }

    @Test fun unmuteRestoresTheSamplesOfTheNextBuffer() {
        val rec = Recording(); val gate = MuteGateAudioSink(rec)
        gate.configure(config())
        LocalOutputMute.set(true); gate.handleBuffer(pcm(4), 0L, 1)
        LocalOutputMute.set(false)
        val b = pcm(4); val expected = ByteArray(b.remaining()).also { b.duplicate().get(it) }
        gate.handleBuffer(b, 1L, 1)
        assertTrue(rec.offered[0].all { it == 0.toByte() })
        assertArrayEquals(expected, rec.offered[1])
    }

    @Test fun aPartiallyConsumedBufferStaysSilentOnTheRetry() {
        LocalOutputMute.set(true)
        val rec = Recording(); rec.fake.bytesToConsumePerCall = 8
        val gate = MuteGateAudioSink(rec); gate.configure(config())
        val b = pcm(8)
        assertFalse(gate.handleBuffer(b, 0L, 1)); assertEquals(8, b.position())
        gate.handleBuffer(b, 0L, 1)
        assertTrue(rec.offered.all { chunk -> chunk.all { it == 0.toByte() } })
    }

    @Test fun aReadOnlySourceIsSilencedAndAdvancedWithoutBeingWritten() {
        LocalOutputMute.set(true)
        val rec = Recording(); val gate = MuteGateAudioSink(rec); gate.configure(config())
        val b = pcm(4, readOnly = true)
        assertTrue(gate.handleBuffer(b, 0L, 1))
        assertTrue(rec.offered.single().all { it == 0.toByte() })
        assertFalse(b.hasRemaining())
    }

    @Test fun aBitstreamIsNeverZeroed() {
        LocalOutputMute.set(true)
        val rec = Recording(); val gate = MuteGateAudioSink(rec)
        gate.configure(config(mime = MimeTypes.AUDIO_AC3, pcm = Format.NO_VALUE))
        val b = pcm(4); val expected = ByteArray(b.remaining()).also { b.duplicate().get(it) }
        gate.handleBuffer(b, 0L, 1)
        assertArrayEquals(expected, rec.offered.single())
    }

    @Test fun theBitPerfectPathGetsSilenceThenSamplesAgain() {
        val normal = FakeAudioSink()
        val outputs = BitPerfectAudioSinkTest.FakeOutputs()
        val gate = MuteGateAudioSink(BitPerfectRoutingSink(normal, BitPerfectAudioSink(outputs)))
        gate.configure(config())
        LocalOutputMute.set(true)
        assertTrue(gate.handleBuffer(pcm(8), 0L, 1))
        val dac = outputs.opened.single()
        assertTrue("bit-perfect output opened, the normal sink untouched", normal.handleBufferCallCount == 0)
        assertEquals(8 * dac.frameBytes, dac.bytes.size())
        assertTrue("every byte written while muted is zero", dac.bytes.toByteArray().all { it == 0.toByte() })
        val silent = dac.bytes.size()
        LocalOutputMute.set(false)
        assertTrue(gate.handleBuffer(pcm(8), 1L, 1))
        assertTrue("signal is back after unmute", dac.bytes.toByteArray().drop(silent).any { it != 0.toByte() })
    }

    @Test fun theGateNeverWritesThePlayerVolume() {
        var volumes = mutableListOf<Float>()
        val probe = object : ForwardingAudioSink(FakeAudioSink()) { override fun setVolume(volume: Float) { volumes += volume } }
        val gate = MuteGateAudioSink(probe)
        gate.setVolume(0.6f); LocalOutputMute.set(true); gate.setVolume(0.6f); LocalOutputMute.set(false)
        assertEquals(listOf(0.6f, 0.6f), volumes)
    }

    private fun ac3() = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AC3).setSampleRate(48000).setChannelCount(6).build()
    private fun pcmFormat() = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_RAW).setPcmEncoding(C.ENCODING_PCM_16BIT)
        .setSampleRate(44100).setChannelCount(2).build()

    /**
     * Media3's renderer takes the passthrough decoder exactly when `sink.supportsFormat(format)` is true
     * (MediaCodecAudioRenderer.getDecoderInfos), so this is what decides whether encoded bytes reach the gate.
     * A route that carries AC-3 directly is modelled by a delegate that says so.
     */
    @Test fun encodedAudioReachesTheSinkThroughTheRoutingLayerWhenNothingRefusesIt() {
        val gate = MuteGateAudioSink(BitPerfectRoutingSink(FakeAudioSink(), BitPerfectAudioSink(BitPerfectAudioSinkTest.FakeOutputs())))
        assertTrue(gate.supportsFormat(ac3()))
        assertEquals(AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY, gate.getFormatSupport(ac3()))
    }

    @Test fun inARoomPassthroughIsRefusedSoTheCodecDecodesToPcm() {
        LocalOutputMute.arm(true)
        val gate = MuteGateAudioSink(BitPerfectRoutingSink(FakeAudioSink(), BitPerfectAudioSink(BitPerfectAudioSinkTest.FakeOutputs())))
        assertFalse(gate.supportsFormat(ac3()))
        assertEquals(AudioSink.SINK_FORMAT_UNSUPPORTED, gate.getFormatSupport(ac3()))
    }

    @Test fun inARoomPcmAndTheBitPerfectPathAreAnsweredAsBefore() {
        val gate = MuteGateAudioSink(BitPerfectRoutingSink(FakeAudioSink(), BitPerfectAudioSink(BitPerfectAudioSinkTest.FakeOutputs())))
        val before = gate.getFormatSupport(pcmFormat())
        LocalOutputMute.arm(true)
        assertEquals(before, gate.getFormatSupport(pcmFormat()))
        assertTrue(gate.supportsFormat(pcmFormat()))
    }

    /** Like DefaultAudioSink: after backpressure the same buffer instance must come back, never another. */
    private class StrictSink(val fake: FakeAudioSink = FakeAudioSink()) : ForwardingAudioSink(fake) {
        private var held: ByteBuffer? = null
        val offered = mutableListOf<ByteArray>()
        override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
            require(held == null || held === buffer) { "a different buffer was handed over while one was still being written" }
            val copy = ByteArray(buffer.remaining()); buffer.duplicate().get(copy); offered += copy
            val done = super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
            held = if (done) null else buffer
            return done
        }
    }

    @Test fun aReadOnlyBufferMeetsTheSameBufferContractOnEveryRetry() {
        LocalOutputMute.set(true)
        val strict = StrictSink(); strict.fake.bytesToConsumePerCall = 8
        val gate = MuteGateAudioSink(strict); gate.configure(config())
        val source = pcm(8, readOnly = true) // 32 bytes, taken 8 at a time
        var retries = 0
        while (!gate.handleBuffer(source, 0L, 1)) { retries++; assertTrue("no progress", retries < 10) }
        assertEquals(3, retries)
        assertFalse(source.hasRemaining())
        assertTrue(strict.offered.all { chunk -> chunk.all { it == 0.toByte() } })
    }

    // ---- the opposite transition: forwarded unmuted first, muted before the sink has taken it all ----

    @Test fun muteArrivingMidBufferKeepsTheSameInstanceForAReadOnlySource() {
        val strict = StrictSink(); strict.fake.bytesToConsumePerCall = 8
        val gate = MuteGateAudioSink(strict); gate.configure(config())
        val source = pcm(8, readOnly = true)
        assertFalse(gate.handleBuffer(source, 0L, 1)) // unmuted: the original goes down, 8 of 32 bytes taken
        LocalOutputMute.set(true)
        var retries = 0
        while (!gate.handleBuffer(source, 0L, 1)) { retries++; assertTrue("no progress", retries < 10) }
        assertFalse(source.hasRemaining())
        // The next buffer is silenced as usual.
        assertTrue(gate.handleBuffer(pcm(2), 1L, 1)); assertTrue(strict.offered.last().all { it == 0.toByte() })
    }

    @Test fun muteArrivingMidBufferSilencesTheRestOfAWritableSource() {
        val strict = StrictSink(); strict.fake.bytesToConsumePerCall = 8
        val gate = MuteGateAudioSink(strict); gate.configure(config())
        val source = pcm(8)
        assertFalse(gate.handleBuffer(source, 0L, 1))
        LocalOutputMute.set(true)
        while (!gate.handleBuffer(source, 0L, 1)) Unit
        assertTrue("what was offered after the mute is silent", strict.offered.drop(1).all { c -> c.all { it == 0.toByte() } })
        assertTrue("what went down before it was the signal", strict.offered.first().any { it != 0.toByte() })
    }

    // ---- an encoded stream already running when the room is entered ----

    @Test fun anEncodedStreamIsReportedAndRefusesTheMute() {
        val gate = MuteGateAudioSink(FakeAudioSink())
        gate.configure(config(mime = MimeTypes.AUDIO_AC3, pcm = Format.NO_VALUE))
        assertTrue(LocalOutputMute.encoded.value)
        assertFalse("cannot be silenced, so it is not claimed", LocalOutputMute.set(true))
        assertFalse(LocalOutputMute.muted.value)
        gate.configure(config())
        assertFalse(LocalOutputMute.encoded.value)
        assertTrue(LocalOutputMute.set(true))
    }

    @Test fun aBitstreamThatStartsWhileMutedClearsTheMuteInsteadOfPretendingToHoldIt() {
        val gate = MuteGateAudioSink(FakeAudioSink())
        gate.configure(config()); LocalOutputMute.set(true)
        gate.configure(config(mime = MimeTypes.AUDIO_AC3, pcm = Format.NO_VALUE))
        assertFalse(LocalOutputMute.muted.value)
    }

    @Test fun releaseAndResetForgetTheEncodedStream() {
        val gate = MuteGateAudioSink(FakeAudioSink())
        gate.configure(config(mime = MimeTypes.AUDIO_AC3, pcm = Format.NO_VALUE))
        gate.reset(); assertFalse(LocalOutputMute.encoded.value)
        gate.configure(config(mime = MimeTypes.AUDIO_AC3, pcm = Format.NO_VALUE))
        gate.release(); assertFalse(LocalOutputMute.encoded.value)
    }

    @Test fun enteringARoomOnABitstreamAsksForTheExistingPcmHandoffAndNothingElseDoes() {
        val gate = MuteGateAudioSink(FakeAudioSink())
        gate.configure(config())
        LocalOutputMute.arm(true); assertFalse("PCM already: no rebuild", LocalOutputMute.needsPcmHandoff())
        LocalOutputMute.arm(false)
        gate.configure(config(mime = MimeTypes.AUDIO_AC3, pcm = Format.NO_VALUE))
        assertFalse("outside a room nothing changes", LocalOutputMute.needsPcmHandoff())
        LocalOutputMute.arm(true); assertTrue(LocalOutputMute.needsPcmHandoff())
        gate.release(); assertFalse("after the rebuild released the old deck", LocalOutputMute.needsPcmHandoff())
    }
    @Test fun silenceByteMatchesPcmEncoding() {
        assertEquals(0x80.toByte(), silenceFillByte(C.ENCODING_PCM_8BIT))
        assertEquals(0x00.toByte(), silenceFillByte(C.ENCODING_PCM_16BIT))
        assertEquals(0x00.toByte(), silenceFillByte(C.ENCODING_PCM_FLOAT))
        assertEquals(0x00.toByte(), silenceFillByte(Format.NO_VALUE))
    }
}
