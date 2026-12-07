/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.addons

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Contracts only: what Melo reads from an add-on's answers, with no network. */
class AddonTest {
    private fun manifest(json: String) = AddonClient.JSON.decodeFromString(AddonManifest.serializer(), json)
    private fun stream(json: String) = AddonClient.JSON.decodeFromString(AddonStream.serializer(), json)

    @Test fun manifestReadsFlagsAndQualityChoices() {
        val m = manifest(
            """{"id":"x","name":"Catalogue","version":"1.2","resources":["search","stream"],
               "allowDownloads":0,"checkValidLossless":"1",
               "settings":[{"key":"quality","type":"select","default":"max",
                 "options":[{"value":"max","label":"Max"},{"value":"high","label":"High"},{"value":"low","label":"Low"}]}],
               "somethingNew":{"a":1}}""",
        )
        assertTrue(m.isPlayable)
        assertFalse(m.downloadsAllowed)
        assertTrue(m.requiresLosslessOutput)
        assertFalse(m.requiresAttestation)
        assertEquals(listOf("max", "high", "low"), m.qualityOptions.map { it.value })
        assertEquals("Catalogue", m.displayName)
    }

    @Test fun manifestWithoutSearchIsNotPlayableAndMissingFlagsDefault() {
        val m = manifest("""{"id":"only-meta","resources":["catalog"]}""")
        assertFalse(m.isPlayable)
        assertTrue(m.downloadsAllowed)
        assertFalse(m.requiresLosslessOutput)
        assertEquals("only-meta", m.displayName)
        assertTrue(manifest("""{"id":"y"}""").isPlayable)
    }

    @Test fun dashAnswerIsReadAsDashFlac() {
        val s = stream(
            """{"url":"https://cdn.example/m/1.mpd","format":"dash","quality":"Lossless · 16-bit / 44.1 kHz · 892 kbps",
               "codec":"flac","container":"mp4","manifest":"dash","encrypted":false,
               "sampleRate":44100,"bitDepth":16,"bitrate":891855}""",
        )
        assertEquals(StreamTransport.Dash, s.transport)
        assertFalse(s.isEncrypted)
        val format = StreamFormat.of(s)
        assertEquals(true, format.isLossless)
        assertEquals(16, format.bitDepth)
        assertEquals(44_100, format.sampleRateHz)
    }

    @Test fun transportFollowsTheAddressWhenUndeclared() {
        assertEquals(StreamTransport.Hls, stream("""{"url":"https://h/x/list.m3u8?sig=1"}""").transport)
        assertEquals(StreamTransport.Dash, stream("""{"url":"https://h/x.mpd"}""").transport)
        assertEquals(StreamTransport.File, stream("""{"url":"https://h/x.flac","format":"flac"}""").transport)
    }

    @Test fun anyNamedSchemeCountsAsEncrypted() {
        assertTrue(stream("""{"url":"https://h/a","encrypted":"widevine"}""").isEncrypted)
        assertTrue(stream("""{"url":"https://h/a","encrypted":true}""").isEncrypted)
        assertFalse(stream("""{"url":"https://h/a","encrypted":"none"}""").isEncrypted)
        assertFalse(stream("""{"url":"https://h/a"}""").isEncrypted)
    }

    @Test fun lossyCodecIsNotLossless() {
        assertEquals(false, StreamFormat.of(stream("""{"url":"https://h/a","codec":"aac","bitrate":320000}""")).isLossless)
        assertNull(StreamFormat.of(stream("""{"url":"https://h/a"}""")).isLossless)
    }

    @Test fun losslessBeatsLossyAndHigherResolutionWins() {
        val cd = StreamFormat(true, 16, 44_100, 900)
        val hiRes = StreamFormat(true, 24, 96_000, 3000)
        val lossy = StreamFormat(false, null, 44_100, 320)
        assertTrue(cd.beats(lossy))
        assertFalse(lossy.beats(cd))
        assertTrue(hiRes.beats(cd))
        assertTrue(cd.beats(null))
    }

    @Test fun tooShortCatchesPreviewClips() {
        val lossless = StreamFormat(true, 16, 44_100, null)
        // 30 s of CD audio passed off as a 4-minute track.
        assertTrue(AddonResolver.tooShort(30L * 900_000 / 8, lossless, expectedSec = 240, slackSec = 5))
        // A whole FLAC track at a low lossless rate.
        assertFalse(AddonResolver.tooShort(240L * 600_000 / 8, lossless, expectedSec = 240, slackSec = 5))
        // Nothing known: never refused.
        assertFalse(AddonResolver.tooShort(0, lossless, expectedSec = 240, slackSec = 5))
    }

    @Test fun rowHintsTellQualityAndAtmosApart() {
        val hiRes = AddonTrack(id = "1", title = "t", format = "flac", audioQuality = "HI_RES_LOSSLESS")
        val cd = AddonTrack(id = "2", title = "t", format = "flac", audioQuality = "LOSSLESS")
        val atmos = AddonTrack(id = "3", title = "t", audioModes = listOf("DOLBY_ATMOS"))
        assertTrue(hiRes.isHiRes && hiRes.isLossless)
        assertTrue(!cd.isHiRes && cd.isLossless)
        assertTrue(atmos.isDolbyAtmos)
        assertFalse(cd.isDolbyAtmos)
        assertEquals(240, AddonTrack(duration = 240.6).durationSec)
    }

    @Test fun matcherPrefersTheSameRecording() {
        val target = AddonMatcher.Target(title = "Blinding Lights", artist = "The Weeknd", durationSec = 200)
        val rows = listOf(
            AddonTrack(id = "cover", title = "Blinding Lights", artist = "Tribute Band", duration = 200.0),
            AddonTrack(id = "remix", title = "Blinding Lights (Chromatics Remix)", artist = "The Weeknd", duration = 389.0),
            AddonTrack(id = "real", title = "Blinding Lights", artist = "The Weeknd", duration = 201.0),
        )
        assertEquals("real", AddonMatcher.ranked(rows, target).first().streamId)
        assertTrue(AddonMatcher.queries(target).isNotEmpty())
    }

    @Test fun addonIdsRoundTrip() {
        val id = AddonUris.trackId("abc123", "t_408871384")
        assertTrue(AddonUris.isAddonTrack(id))
        assertEquals("abc123" to "t_408871384", AddonUris.split(id))
        assertNull(AddonUris.split("addon:abc123"))
        assertNull(AddonUris.split("spotify:track:x"))
        assertEquals(`in`.melo.data.MusicSource.Addon, `in`.melo.data.musicSourceOf(id))
    }

    @Test fun pastedAddressesAreNormalisedAndRedacted() {
        assertEquals("https://h.example/a/key/all", AddonClient.normalizeBase(" https://h.example/a/key/all/manifest.json "))
        assertEquals("https://h.example/a", AddonClient.normalizeBase("https://h.example/a/"))
        assertEquals("https://h.example/***", AddonClient.redact("https://h.example/a/secret/all/manifest.json"))
    }
}

class OriginStreamShapeTest {
    private val reply = """{"url":"https://origin.tinymong.dev/audio/qobuz:216550501","format":"flac","quality":"24-bit/48kHz","sampleRate":48000,"bitDepth":24,"headers":{},"provider":"cache"}"""

    @Test fun theOriginsStreamReplyIsALosslessFileWith24Bits48kHzAndNoLength() {
        val stream = AddonClient.JSON.decodeFromString<AddonStream>(reply)
        val resolved = ResolvedStream("o", "Origin", "qobuz:216550501", stream, durationSec = null)
        val f = resolved.format
        assertEquals(true, f.isLossless)
        assertEquals(24, f.bitDepth)
        assertEquals(48_000, f.sampleRateHz)
        assertEquals(null, f.kbps)
        assertEquals(null, resolved.durationSec)
        assertEquals(StreamTransport.File, stream.transport)
        assertFalse(stream.isEncrypted)
    }

    @Test fun thatFormatIsWorthSwappingForOverYoutubeOpus128() {
        val f = StreamFormat.of(AddonClient.JSON.decodeFromString<AddonStream>(reply))
        assertTrue(`in`.melo.playback.LosslessUpgrade.worthSwapping(f, playingKbps = 128))
        assertTrue(`in`.melo.playback.LosslessUpgrade.worthSwapping(f, playingKbps = null))
    }

    @Test fun aRowThatStatesNoLengthIsKeptBehindTheOnesThatAgreeAndAStatedMismatchIsDropped() {
        val target = AddonMatcher.Target("Song", "Artist", durationSec = 216)
        val ok = AddonTrack(id = "ok", title = "Song", artist = "Artist", duration = 217.0)
        val none = AddonTrack(id = "none", title = "Song", artist = "Artist")
        val off = AddonTrack(id = "off", title = "Song", artist = "Artist", duration = 302.0)
        val (same, unknown, other) = AddonMatcher.splitByLength(listOf(off, none, ok), target, 5)
        assertEquals(listOf("ok"), same.map { it.id })
        assertEquals(listOf("none"), unknown.map { it.id })
        assertEquals(listOf("off"), other.map { it.id })
    }

    @Test fun aLengthSentInMillisecondsIsReadAsSeconds() {
        assertEquals(216, AddonTrack(duration = 216_000.0).durationSec)
        assertEquals(216, AddonTrack(durationMs = 216_000.0).durationSec)
        assertEquals(216, AddonTrack(duration = 216.0).durationSec)
        assertEquals(null, AddonTrack().durationSec)
    }
}

/** The origin's search row states bitDepth and sampleRate but no quality text. */
class OriginRowQualityTest {
    private val row = """{"key":"qobuz:216550501","provider":"qobuz","title":"Song","artist":"Artist","album":"Album","durationMs":216000,"isrc":"USRC17607839","cover":"https://c.example/1.jpg","bitDepth":24,"sampleRate":44100}"""
    private fun decode(json: String = row) = AddonClient.JSON.decodeFromString<AddonTrack>(json)

    @Test fun theRowIsReadByItsKeyAndCover() {
        val r = decode()
        assertEquals("qobuz:216550501", r.streamId)
        assertEquals("https://c.example/1.jpg", r.artwork)
        assertEquals(216, r.durationSec)
    }

    @Test fun anIdAndAKeyTogetherDoNotBreakTheRow() {
        val r = decode("""{"id":"330669909","key":"mono:330669909","title":"T"}""")
        assertEquals("330669909", r.id); assertEquals("mono:330669909", r.key)
    }

    @Test fun measuredDepthAndRateMakeItLosslessAndHiResWithNoText() {
        val r = decode()
        assertTrue(r.isLossless)
        assertTrue(r.isHiRes)
    }

    @Test fun sixteenBitAtCdRateIsLosslessButNotHiRes() {
        val r = decode("""{"key":"k","bitDepth":16,"sampleRate":44100}""")
        assertTrue(r.isLossless); assertFalse(r.isHiRes)
    }

    @Test fun aDepthWithoutARateAndARateWithoutADepthStayUnknown() {
        assertFalse(decode("""{"key":"k","bitDepth":24}""").isLossless)
        assertFalse(decode("""{"key":"k","sampleRate":44100}""").isLossless)
        assertFalse(decode("""{"key":"k","bitDepth":8,"sampleRate":44100}""").isLossless)
        assertFalse(AddonTrack(title = "T").isLossless)
    }

    @Test fun theTextHintsStillCountOnTheirOwn() {
        assertTrue(AddonTrack(audioQuality = "LOSSLESS").isLossless)
        assertTrue(AddonTrack(format = "flac").isLossless)
    }

    @Test fun kilohertzInTheRateFieldIsRead() {
        assertEquals(44_100, decode("""{"key":"k","bitDepth":16,"sampleRate":44.1}""").sampleRateHz)
    }

    @Test fun theRowSurvivesTheMatcherAndIsPreferredOverAnUnmeasuredOne() {
        val target = AddonMatcher.Target("Song", "Artist", durationSec = 216, album = "Album")
        val origin = decode()
        val plain = AddonTrack(id = "p", title = "Song", artist = "Artist", album = "Album", duration = 216.0)
        val ranked = AddonMatcher.ranked(listOf(plain, origin), target)
        assertTrue("ranked out: $ranked", ranked.any { it.streamId == "qobuz:216550501" })
        val kept = ranked.filter { AddonMatcher.sharesArtist(target.artist, it.artist) }
        val (same, unknown, other) = AddonMatcher.splitByLength(kept, target, 5)
        assertTrue(same.any { it.streamId == "qobuz:216550501" })
        assertTrue(other.isEmpty())
        assertEquals("qobuz:216550501", AddonResolver.preferred(same + unknown, target, 3).first().streamId)
    }

    @Test fun aStreamAnswerWithOnlyMeasuredFieldsIsLossless() {
        val s = AddonClient.JSON.decodeFromString<AddonStream>("""{"url":"https://o.example/a","bitDepth":24,"sampleRate":48000}""")
        assertEquals(true, StreamFormat.of(s).isLossless)
        val lossy = AddonClient.JSON.decodeFromString<AddonStream>("""{"url":"https://o.example/a","codec":"aac","bitDepth":16,"sampleRate":44100}""")
        assertEquals(false, StreamFormat.of(lossy).isLossless)
    }
}

/** What `/stream/<…>` is asked for, against a real local HTTP server. */
class StreamIdRequestTest {
    private val paths = java.util.concurrent.CopyOnWriteArrayList<String>()
    private lateinit var server: com.sun.net.httpserver.HttpServer

    @org.junit.Before fun start() {
        server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val path = ex.requestURI.rawPath
            paths += path
            val (code, body) = when {
                path == "/stream/mono:330669909" -> 200 to """{"url":"https://o.example/a.flac","format":"flac","bitDepth":24,"sampleRate":44100}"""
                path == "/stream/330669909" -> 404 to """{"error":"ambiguous id"}"""
                path == "/stream/12345" -> 200 to """{"url":"https://o.example/b.flac","format":"flac"}"""
                else -> 404 to "{}"
            }
            val bytes = body.toByteArray()
            ex.sendResponseHeaders(code, bytes.size.toLong()); ex.responseBody.use { it.write(bytes) }
        }
        server.start()
    }
    @org.junit.After fun stop() = server.stop(0)

    private fun client() = AddonClient("http://127.0.0.1:${server.address.port}", http = okhttp3.OkHttpClient())
    private fun row(json: String) = AddonClient.JSON.decodeFromString<AddonTrack>(json)

    @Test fun aRowWithTheCompositeKeyOpensTheKeyEvenWhenItsIdIsBare() = kotlinx.coroutines.runBlocking {
        val r = row("""{"id":"330669909","key":"mono:330669909","title":"T"}""")
        assertEquals("mono:330669909", r.streamId)
        assertEquals("https://o.example/a.flac", client().stream(r.streamId, AddonClient.TIER_LOSSLESS).getOrThrow().url)
        assertTrue(paths.any { it == "/stream/mono:330669909" })
        assertTrue(paths.none { it == "/stream/330669909" })
    }

    @Test fun aRowWhoseIdAndKeyAreBothCompositeOpensThatKey() = kotlinx.coroutines.runBlocking {
        val r = row("""{"id":"mono:330669909","key":"mono:330669909"}""")
        client().stream(r.streamId, AddonClient.TIER_LOSSLESS).getOrThrow()
        assertEquals(listOf("/stream/mono:330669909"), paths.filter { it.startsWith("/stream/") })
    }

    @Test fun aBareIdWithNoKeyIsUsedUnchanged() = kotlinx.coroutines.runBlocking {
        val r = row("""{"id":"12345","title":"T"}""")
        assertEquals("12345", r.streamId)
        client().stream(r.streamId, AddonClient.TIER_LOSSLESS).getOrThrow()
        assertEquals(listOf("/stream/12345"), paths.filter { it.startsWith("/stream/") })
    }

    @Test fun anAmbiguousIdAnswerIsRecognisedFromTheBodyAndAskedForOnce() = kotlinx.coroutines.runBlocking {
        val failure = client().stream("330669909", AddonClient.TIER_LOSSLESS).exceptionOrNull()
        assertTrue(failure is AddonNotFound)
        assertTrue((failure as AddonNotFound).ambiguous)
        assertEquals(1, paths.count { it == "/stream/330669909" })
        assertFalse(AddonNotFound("{}").ambiguous)
        assertFalse(AddonNotFound(null).ambiguous)
    }
}
