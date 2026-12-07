/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.warm

import `in`.melo.data.friends.FriendsTransport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import java.util.concurrent.atomic.AtomicInteger

/** What the origin is asked to have ready: metadata only, never a key or an address. */
data class WarmTrack(val title: String, val artist: String, val album: String, val durationMs: Long, val isrc: String? = null)

/** The origin's own count of the warm jobs it has. */
data class WarmStatus(val queued: Int = 0, val active: Int = 0, val done: Int = 0, val failed: Int = 0)

interface WarmApi {
    /** Sends one batch; throws when it cannot be sent. */
    suspend fun warm(batch: List<WarmTrack>)
    suspend fun status(): WarmStatus?
}

/** `POST {origin}/warm {tracks:[…]}` and `GET {origin}/warm/status`. */
class HttpWarmApi(
    private val transport: FriendsTransport,
    private val originBase: String = `in`.melo.data.addons.AddonPresets.ORIGIN_URL,
) : WarmApi {
    override suspend fun warm(batch: List<WarmTrack>) {
        val reply = transport.send("POST", url("/warm"), emptyMap(), body(batch))
        if (reply.code !in 200..299) error("HTTP ${reply.code}")
    }

    override suspend fun status(): WarmStatus? = try {
        val reply = transport.send("GET", url("/warm/status"), emptyMap(), null)
        if (reply.code in 200..299) parseStatus(reply.body) else null
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private fun url(path: String) = originBase.trimEnd('/') + path

    companion object {
        fun body(batch: List<WarmTrack>): String = buildJsonObject {
            put("tracks", JsonArray(batch.map { t ->
                buildJsonObject {
                    put("title", JsonPrimitive(t.title)); put("artist", JsonPrimitive(t.artist)); put("album", JsonPrimitive(t.album))
                    put("durationMs", JsonPrimitive(t.durationMs))
                    t.isrc?.takeIf { it.isNotBlank() }?.let { put("isrc", JsonPrimitive(it)) }
                }
            }))
        }.toString()

        fun parseStatus(body: String): WarmStatus? = runCatching {
            val o = Json.parseToJsonElement(body) as JsonObject
            fun n(k: String) = (o[k] as? JsonPrimitive)?.intOrNull ?: 0
            WarmStatus(n("queued"), n("active"), n("done"), n("failed"))
        }.getOrNull()
    }
}

/**
 * Tells the origin which songs the listener is likely to play, so they are lossless on the server
 * before a tap. Fire-and-forget: nothing here waits on, or fails, the UI or playback. Each song is
 * sent once per session; nothing is sent while [enabled] is false or [online] is false.
 */
class Warmer(
    private val scope: CoroutineScope,
    private val api: WarmApi,
    private val enabled: () -> Boolean,
    private val online: () -> Boolean,
    /** False while a list is being scrolled: the look-ahead waits (see [flush]). */
    private val idle: () -> Boolean = { true },
) {
    private var pending: Pair<String, List<WarmTrack>>? = null
    private val seen = HashSet<String>()
    private var lastCurrent: String? = null
    private var swept = false
    private val failureCount = AtomicInteger()
    /** The one debug counter: batches that could not be sent. */
    val failures: Int get() = failureCount.get()

    /** A playlist or album opened: its first [OPEN_LIMIT] songs. */
    fun opened(tracks: List<WarmTrack>) = submit(tracks.take(OPEN_LIMIT))

    /**
     * [currentId] became the current song: the [LOOK_AHEAD] after it, once per change of song.
     * Nothing is sent while nothing [playing] or while a list is scrolling; the latest change is kept for [flush].
     */
    fun lookAhead(currentId: String, upcoming: List<WarmTrack>, playing: Boolean = true) {
        if (currentId == lastCurrent) { pending = null; return }
        if (!playing || !idle()) { pending = currentId to upcoming; return }
        pending = null
        lastCurrent = currentId
        submit(upcoming.take(LOOK_AHEAD))
    }

    /** Sends the look-ahead that was held back, if it is still allowed to go. */
    fun flush(playing: Boolean = true) { pending?.let { (id, upcoming) -> lookAhead(id, upcoming, playing) } }

    /** After a library sync: the first [SWEEP_LIMIT] saved songs, once per launch (and only once it was allowed to run). */
    fun sweep(saved: List<WarmTrack>) {
        if (swept || !enabled() || !online()) return
        swept = true
        submit(saved.take(SWEEP_LIMIT))
    }

    private fun submit(tracks: List<WarmTrack>) {
        if (tracks.isEmpty() || !enabled() || !online()) return
        val fresh = synchronized(seen) { tracks.filter { it.title.isNotBlank() && seen.add(fingerprint(it)) } }
        if (fresh.isEmpty()) return
        `in`.melo.data.PerfCounters.launched(`in`.melo.data.LaunchSite.OTHER)
        scope.launch {
            for (batch in fresh.chunked(BATCH)) {
                try {
                    api.warm(batch)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    failureCount.incrementAndGet()
                    synchronized(seen) { batch.forEach { seen.remove(fingerprint(it)) } } // a later open may try again
                }
            }
        }
    }

    private fun fingerprint(t: WarmTrack) = "${t.title.trim().lowercase()}|${t.artist.trim().lowercase()}|${t.album.trim().lowercase()}|${t.durationMs / 1000}"

    companion object {
        const val BATCH = 100
        const val OPEN_LIMIT = 100
        const val LOOK_AHEAD = 20
        const val SWEEP_LIMIT = 500
    }
}
