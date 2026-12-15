/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.warm

import `in`.melo.data.addons.AddonPresets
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

/** What the origin is asked to have ready: metadata only, never a key, an address or an account id. */
data class WarmTrack(val title: String, val artist: String, val album: String, val durationMs: Long)

/** The origin's own count of the warm jobs it holds. */
data class WarmStatus(val queued: Int = 0, val active: Int = 0, val done: Int = 0, val failed: Int = 0)

interface WarmApi {
    /** Sends one batch; throws when it could not be sent. */
    suspend fun warm(batch: List<WarmTrack>)
    /** The origin's status, or null when it cannot say. */
    suspend fun status(): WarmStatus?
}

/** One HTTP exchange: method, address and JSON body (null for none) in; status code and body out. */
fun interface WarmTransport {
    suspend fun send(method: String, url: String, body: String?): Pair<Int, String>
}

/** `POST {origin}/warm {"tracks":[…]}` and `GET {origin}/warm/status`. */
class HttpWarmApi(
    private val transport: WarmTransport,
    private val originBase: String = AddonPresets.ORIGIN_URL,
) : WarmApi {
    override suspend fun warm(batch: List<WarmTrack>) {
        val (code, _) = transport.send("POST", url("/warm"), body(batch))
        if (code !in 200..299) error("HTTP $code")
    }

    override suspend fun status(): WarmStatus? = try {
        val (code, body) = transport.send("GET", url("/warm/status"), null)
        if (code in 200..299) parseStatus(body) else null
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
 * sent at most once per launch, in batches of at most [BATCH]; nothing is sent while [enabled] or
 * [online] is false.
 */
class Warmer(
    private val scope: CoroutineScope,
    private val api: WarmApi,
    private val enabled: () -> Boolean,
    private val online: () -> Boolean,
) {
    private val seen = HashSet<String>()
    @Volatile private var swept = false
    private val failureCount = AtomicInteger()
    /** Batches that could not be sent; their songs may be sent again later. */
    val failures: Int get() = failureCount.get()

    /** A playlist or album was opened: its first [OPEN_LIMIT] songs. */
    fun opened(tracks: List<WarmTrack>) = submit(tracks.take(OPEN_LIMIT))

    /** The library's saved songs arrived: the first [SWEEP_LIMIT], once per launch (once it was allowed to run). */
    fun sweep(saved: List<WarmTrack>) {
        if (saved.isEmpty() || swept || !enabled() || !online()) return
        swept = true
        submit(saved.take(SWEEP_LIMIT))
    }

    private fun submit(tracks: List<WarmTrack>) {
        if (tracks.isEmpty() || !enabled() || !online()) return
        val fresh = synchronized(seen) { tracks.filter { it.title.isNotBlank() && it.artist.isNotBlank() && seen.add(fingerprint(it)) } }
        if (fresh.isEmpty()) return
        scope.launch {
            for (batch in fresh.chunked(BATCH)) {
                if (!enabled()) break
                try {
                    api.warm(batch)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    failureCount.incrementAndGet()
                    synchronized(seen) { batch.forEach { seen.remove(fingerprint(it)) } }
                }
            }
        }
    }

    private fun fingerprint(t: WarmTrack) =
        "${t.title.trim().lowercase()}|${t.artist.trim().lowercase()}|${t.album.trim().lowercase()}|${t.durationMs / 1000}"

    companion object {
        const val BATCH = 100
        const val OPEN_LIMIT = 100
        const val SWEEP_LIMIT = 500
    }
}
