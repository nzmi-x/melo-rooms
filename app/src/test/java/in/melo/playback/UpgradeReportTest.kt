/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.playback

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.CoroutineScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class UpgradeReportTest {
    /** The player a listener hears: whether the YouTube (Opus) copy keeps playing, and what was swapped in. */
    private class Host { var playing = true; var pauses = 0; var swaps = mutableListOf<String>(); val order = mutableListOf<String>() }

    private val logs = mutableListOf<String>()
    private val diagnostics = mutableListOf<String>()

    @Before fun fresh() {
        UpgradeReports.resetSession()
        logs.clear(); diagnostics.clear()
        UpgradeReports.warn = { logs += it }
        UpgradeReports.diagnostics = { diagnostics += it }
    }

    private fun failure(code: String = "ERROR_CODE_IO_BAD_HTTP_STATUS", probe: StreamProbe? = null) =
        UpgradeFailure.of("ytm://track/a", code, "https://origin.tinymong.dev/audio/qobuz:1?x=secret", probe)

    @Test fun anAuditionErrorSurfacesTheCodeNameAndLeavesTheCurrentItemPlaying() = runTest {
        val host = Host()
        val ok = UpgradeFlow.attempt("copy", { AuditionResult.Failed(failure("ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED")) }) { s, _ -> host.swaps += s }
        assertFalse(ok)
        assertTrue(host.swaps.isEmpty()) // nothing was swapped in
        assertTrue(host.playing && host.pauses == 0) // and the Opus copy never stopped
        assertTrue(logs.single().contains("ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED"))
        assertTrue(diagnostics.single().contains("host=origin.tinymong.dev"))
        assertFalse(diagnostics.single().contains("secret")) // the address is never written, only its host
        assertEquals("ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED", UpgradeReports.last?.errorCodeName)
    }

    @Test fun aSuccessfulAuditionSwapsOnlyAfterItIsReady() = runTest {
        val host = Host()
        val ok = UpgradeFlow.attempt("copy", {
            host.order += "audition"
            AuditionResult.Ready(14_000)
        }) { s, provedTo -> host.order += "swap:$s:$provedTo"; host.swaps += s }
        assertTrue(ok)
        assertEquals(listOf("audition", "swap:copy:14000"), host.order)
        assertTrue(logs.isEmpty())
    }

    @Test fun aTruncatedBodyIsReportedAsTruncated() {
        val probe = StreamProbe().apply { status = 206; contentType = "audio/flac"; promised("bytes 0-9999999/10000000", null); received(65_536) }
        val f = failure("ERROR_CODE_IO_UNSPECIFIED", probe)
        assertEquals(UpgradeFailure.Kind.Truncated, f.kind)
        assertEquals(65_536L, f.receivedBytes); assertEquals(10_000_000L, f.expectedBytes)
        assertTrue(f.detail().contains("http=206") && f.detail().contains("type=audio/flac") && f.detail().contains("bytes=65536/10000000") && f.detail().contains("kind=Truncated"))
    }

    @Test fun aWrongContentTypeAnAHttpRefusalAndAFullBodyAreDistinguished() {
        val wrongType = StreamProbe().apply { status = 206; contentType = "text/html; charset=utf-8"; promised("bytes 0-99/100", null); received(100) }
        assertEquals(UpgradeFailure.Kind.WrongContentType, failure(probe = wrongType).kind)
        val refused = StreamProbe().apply { status = 404; contentType = "application/json" }
        assertEquals(UpgradeFailure.Kind.Http, failure(probe = refused).kind)
        val complete = StreamProbe().apply { status = 206; contentType = "audio/flac"; promised("bytes 0-99/100", null); received(100) }
        assertEquals(UpgradeFailure.Kind.Other, failure(probe = complete).kind)
        assertEquals(UpgradeFailure.Kind.Other, failure(probe = null).kind)
    }

    @Test fun promisedBytesComeFromContentRangeElseContentLength() {
        assertEquals(500L, StreamProbe().apply { promised("bytes 0-9/500", "10") }.expectedBytes)
        assertEquals(10L, StreamProbe().apply { promised(null, "10") }.expectedBytes)
        assertEquals(null, StreamProbe().apply { promised(null, null) }.expectedBytes)
    }

    @Test fun onlyTheFirstFailureOfASessionReachesTheSnackbarButEveryOneIsLogged() = runTest(UnconfinedTestDispatcher()) {
        val said = mutableListOf<String>()
        UpgradeReports.snackbar.onEach { said += it.errorCodeName }.launchIn(CoroutineScope(UnconfinedTestDispatcher(testScheduler)))
        UpgradeReports.failed(failure("ERROR_CODE_A"))
        UpgradeReports.failed(failure("ERROR_CODE_B"))
        assertEquals(listOf("ERROR_CODE_A"), said)
        assertEquals(2, logs.size); assertEquals(2, diagnostics.size)
        assertEquals("Upgrade failed: ERROR_CODE_A", UpgradeFailure.of("m", "ERROR_CODE_A", null, null).message())
    }

    @Test fun opusKeepsPlayingThroughAFailedUpgradeAndAReportedSwapFailure() = runTest {
        val host = Host()
        repeat(3) { UpgradeFlow.attempt("copy", { AuditionResult.Failed(failure("ERROR_CODE_TIMEOUT")) }) { s, _ -> host.swaps += s } }
        assertTrue(host.playing); assertEquals(0, host.pauses); assertTrue(host.swaps.isEmpty())
    }

    @Test fun audioLikeContentTypes() {
        assertTrue(UpgradeFailure.audioLike("audio/flac")); assertTrue(UpgradeFailure.audioLike("application/octet-stream; x=y"))
        assertFalse(UpgradeFailure.audioLike("text/html")); assertFalse(UpgradeFailure.audioLike("application/json"))
    }

    @Test fun anUpgradeWithZeroAddonsIsLoudOnceInTheSnackbarAndStopsThere() = runTest(UnconfinedTestDispatcher()) {
        var notices = 0
        UpgradeReports.noAddon.onEach { notices++ }.launchIn(CoroutineScope(UnconfinedTestDispatcher(testScheduler)))
        var auditions = 0
        suspend fun upgrade(addons: Int) { if (UpgradeReports.requested(addons)) UpgradeFlow.attempt("c", { auditions++; AuditionResult.Ready(1) }) { _, _ -> } }
        upgrade(0); upgrade(0); upgrade(0)
        assertEquals(1, notices) // one snackbar per session
        assertEquals(3, logs.size) // every request is a WARN
        assertTrue(logs.all { it.contains("no add-on") })
        assertEquals(0, auditions) // and nothing was started, so nothing spins
        upgrade(1)
        assertEquals(1, auditions)
        assertEquals(3, logs.size)
    }

    @Test fun theSheetShowsTheLastAttemptsReasonAndStreamFields() {
        val stream = `in`.melo.data.addons.AddonStream(url = "https://origin.tinymong.dev/audio/x", format = "flac", quality = "24-bit/48kHz", sampleRate = 48000.0, bitDepth = 24.0)
        val attempt = UpgradeAttempt(
            "There She Goes", UpgradeAttempt.Outcome.WrongLength, "copy runs 302s against 216s, outside ±5s",
            UpgradeAttempt.describe(stream, null, "origin.tinymong.dev"),
        )
        val rows = attempt.rows().toMap()
        assertEquals("There She Goes", rows[UpgradeAttempt.Field.Track])
        assertEquals("WrongLength", rows[UpgradeAttempt.Field.Outcome])
        assertTrue(rows.getValue(UpgradeAttempt.Field.Reason).contains("302s against 216s"))
        val fields = rows.getValue(UpgradeAttempt.Field.Stream)
        assertTrue(fields.contains("format=flac") && fields.contains("quality=24-bit/48kHz") && fields.contains("lossless=true"))
        assertTrue(fields.contains("depth=24") && fields.contains("rate=48000") && fields.contains("kbps=-") && fields.contains("duration=-s"))
        UpgradeAttempts.record(attempt)
        assertEquals(attempt, UpgradeAttempts.last.value)
        UpgradeAttempts.clear()
    }
}
