/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.playback

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * What the server sent while an add-on copy was being read: the status, the content type, how many
 * bytes arrived and how many were promised, so a 206 with the wrong type or a body cut short can be told
 * from a refusal. Written from the loading thread, read from Main.
 */
internal class StreamProbe {
    @Volatile var status: Int? = null
    @Volatile var contentType: String? = null
    @Volatile var expectedBytes: Long? = null
    private val received = AtomicLong()
    val receivedBytes: Long get() = received.get()
    fun received(n: Int) { if (n > 0) received.addAndGet(n.toLong()) }

    /** The total of `bytes a-b/total`, else the plain length; null when the answer promised none. */
    fun promised(contentRange: String?, contentLength: String?) {
        expectedBytes = contentRange?.substringAfterLast('/', "")?.trim()?.toLongOrNull()
            ?: contentLength?.trim()?.toLongOrNull()
    }
}

/** The latest probe per media id, replaced each time a copy of that item is opened. */
internal object StreamProbes {
    private val probes = ConcurrentHashMap<String, StreamProbe>()
    fun begin(mediaId: String): StreamProbe = StreamProbe().also { probes[mediaId] = it }
    fun last(mediaId: String): StreamProbe? = probes[mediaId]
}

/** Why an upgrade to an add-on's copy did not happen, with what the server had said by then. */
internal data class UpgradeFailure(
    val mediaId: String,
    /** `PlaybackException.errorCodeName`, or one of ours (`LENGTH_MISMATCH`, `NOT_LOSSLESS`, `NOT_READY`, `AUDITION_TIMEOUT`). */
    val errorCodeName: String,
    val host: String? = null,
    val status: Int? = null,
    val contentType: String? = null,
    val receivedBytes: Long? = null,
    val expectedBytes: Long? = null,
) {
    enum class Kind { Http, WrongContentType, Truncated, Other }

    val kind: Kind
        get() = when {
            status != null && status !in 200..299 -> Kind.Http
            status != null && contentType != null && !audioLike(contentType) -> Kind.WrongContentType
            receivedBytes != null && expectedBytes != null && receivedBytes < expectedBytes -> Kind.Truncated
            else -> Kind.Other
        }

    /** What the listener is told, once a session. */
    fun message() = "Upgrade failed: $errorCodeName"

    /** Everything known, for the diagnostics report and the log. The address is never in it, only its host. */
    fun detail() = "upgrade failed $errorCodeName host=${host ?: "-"} http=${status ?: "-"} type=${contentType ?: "-"} " +
        "bytes=${receivedBytes ?: "-"}/${expectedBytes ?: "-"} kind=$kind"

    companion object {
        fun audioLike(type: String): Boolean {
            val t = type.substringBefore(';').trim().lowercase()
            return t.startsWith("audio/") || t == "application/octet-stream" || t == "application/dash+xml" ||
                t == "application/vnd.apple.mpegurl" || t == "application/x-mpegurl" || t == "video/mp4" || t == "binary/octet-stream"
        }

        fun hostOf(url: String?): String? = url?.let { runCatching { java.net.URI(it).host }.getOrNull() }

        fun of(mediaId: String, errorCodeName: String, url: String?, probe: StreamProbe?) = UpgradeFailure(
            mediaId, errorCodeName, hostOf(url), probe?.status, probe?.contentType,
            probe?.receivedBytes, probe?.expectedBytes,
        )
    }
}

/** Where upgrade failures go: the log, the diagnostics report, and (the first one of a session) a snackbar. */
internal object UpgradeReports {
    private val _snackbar = MutableSharedFlow<UpgradeFailure>(extraBufferCapacity = 1)
    /** The first failure of a session, for a snackbar that reads "Upgrade failed: <errorCodeName>". */
    val snackbar: SharedFlow<UpgradeFailure> = _snackbar.asSharedFlow()

    var warn: (String) -> Unit = { runCatching { android.util.Log.w("MeloUpgrade", it) } }
    var diagnostics: (String) -> Unit = { `in`.melo.data.diagnostics.DiagnosticLog.record("upgrade", it) }
    private val _noAddon = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    /** An upgrade was asked for with no add-on to ask: once per session, for a snackbar. */
    val noAddon: SharedFlow<Unit> = _noAddon.asSharedFlow()
    @Volatile private var noAddonAnnounced = false
    @Volatile private var announced = false
    private val _last = java.util.concurrent.atomic.AtomicReference<UpgradeFailure?>()
    val last: UpgradeFailure? get() = _last.get()

    fun failed(failure: UpgradeFailure) {
        _last.set(failure)
        warn(failure.detail())
        diagnostics(failure.detail())
        if (!announced) { announced = true; _snackbar.tryEmit(failure) }
    }

    /**
     * The check an upgrade starts with: false (and loud, once a session in the snackbar, every time in the
     * log) when there is no add-on to ask, so it ends there instead of silently finding nothing.
     */
    fun requested(addonCount: Int): Boolean {
        if (addonCount > 0) return true
        warn("upgrade requested but no add-on is configured; nothing to ask")
        diagnostics("upgrade requested with no add-on configured")
        if (!noAddonAnnounced) { noAddonAnnounced = true; _noAddon.tryEmit(Unit) }
        return false
    }

    internal fun resetSession() { announced = false; noAddonAnnounced = false; _last.set(null) }
}

/** The last attempt to upgrade a track to an add-on's copy, in words, for the audio pipeline sheet. */
internal data class UpgradeAttempt(
    val title: String,
    val outcome: Outcome,
    /** Why, in the words of the guard that decided. */
    val reason: String,
    /** The stream's own fields, when there was a stream. */
    val stream: String? = null,
) {
    enum class Outcome { Switched, NoCopy, NotWorthIt, WrongLength, TooLittleLeft, AuditionFailed, QueueMoved, NoAddon }

    /** What the sheet shows, label first. */
    enum class Field { Track, Outcome, Reason, Stream }

    fun rows(): List<Pair<Field, String>> = buildList {
        add(Field.Track to title.ifBlank { "-" })
        add(Field.Outcome to outcome.name)
        add(Field.Reason to reason.ifBlank { "-" })
        stream?.let { add(Field.Stream to it) }
    }

    companion object {
        /** Every field of a stream answer that a guard looks at, as stated (a dash for what it does not say). */
        fun describe(s: `in`.melo.data.addons.AddonStream, durationSec: Int?, host: String?): String {
            val f = `in`.melo.data.addons.StreamFormat.of(s)
            return "format=${s.format.ifBlank { "-" }} quality=${s.quality.ifBlank { "-" }} lossless=${f.isLossless ?: "?"} " +
                "depth=${f.bitDepth ?: "-"} rate=${f.sampleRateHz ?: "-"} kbps=${f.kbps ?: "-"} duration=${durationSec ?: "-"}s host=${host ?: "-"}"
        }
    }
}

/** The latest [UpgradeAttempt]; one is enough to read why the last track stayed as it was. */
internal object UpgradeAttempts {
    private val _last = kotlinx.coroutines.flow.MutableStateFlow<UpgradeAttempt?>(null)
    val last: kotlinx.coroutines.flow.StateFlow<UpgradeAttempt?> = _last

    fun record(attempt: UpgradeAttempt) {
        _last.value = attempt
        `in`.melo.data.diagnostics.DiagnosticLog.record("upgrade", "${attempt.outcome} '${attempt.title}': ${attempt.reason}")
    }

    internal fun clear() { _last.value = null }
}

/** What an audition came to. */
internal sealed interface AuditionResult {
    /** Opened, agreed on length and format, and buffered [bufferedTo] ms ahead. */
    data class Ready(val bufferedTo: Long) : AuditionResult
    data class Failed(val failure: UpgradeFailure) : AuditionResult
}

/**
 * The order of an upgrade: the copy is proved on a silent player first, and only a [AuditionResult.Ready]
 * one is swapped in. A failure is reported and touches nothing else: the item that is playing carries on.
 */
internal object UpgradeFlow {
    suspend fun <T> attempt(
        stream: T,
        audition: suspend () -> AuditionResult,
        report: (UpgradeFailure) -> Unit = UpgradeReports::failed,
        swap: suspend (T, Long) -> Unit,
    ): Boolean = when (val result = audition()) {
        is AuditionResult.Ready -> { swap(stream, result.bufferedTo); true }
        is AuditionResult.Failed -> { report(result.failure); false }
    }
}
