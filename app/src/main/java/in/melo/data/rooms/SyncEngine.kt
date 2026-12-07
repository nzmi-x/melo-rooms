/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.rooms

import kotlin.math.abs

/** What a renderer should do about its drift from the room timeline. */
sealed interface Decision {
    /** Aligned (or a seek is pending): leave playback alone, and restore speed 1.0. */
    data object None : Decision
    data class Seek(val positionMs: Long) : Decision
    data class Rate(val speed: Float) : Decision
}

/** The room's timeline as this client holds it. */
data class RoomState(
    val connected: Boolean = false,
    val queue: List<TrackRef> = emptyList(),
    val index: Int = -1,
    val playing: Boolean = false,
    val positionMs: Long = 0,
    val at: Long = 0,
    val serverTime: Long = 0,
    val hostId: String? = null,
    val members: List<Member> = emptyList(),
    val you: String? = null,
    val roomName: String? = null,
    /** `public`, `ask` or `private`, as the server last said. */
    val policy: String? = null,
    val bot: BotState? = null,
    /** A `bot.refresh` was sent and no state has come back yet. */
    val botRefreshing: Boolean = false,
    val lastError: ErrorMessage? = null,
)

/**
 * Estimates `serverNow - localNow` from ping/pong samples: the median offset of the
 * last [WINDOW] samples after discarding the one with the worst round trip.
 */
class ClockOffset {
    private data class Sample(val rttMs: Long, val offsetMs: Long)

    private val samples = ArrayDeque<Sample>()

    /** [t0] local send time, [serverTime] from the pong, [t2] local receive time. */
    @Synchronized fun addSample(t0: Long, serverTime: Long, t2: Long) {
        val rtt = (t2 - t0).coerceAtLeast(0)
        samples.addLast(Sample(rtt, serverTime + rtt / 2 - t2))
        while (samples.size > WINDOW) samples.removeFirst()
    }

    val sampleCount: Int @Synchronized get() = samples.size

    @Volatile private var seed: Long? = null

    /**
     * A first estimate from a state frame's `serverTime` (no round-trip known, so it is off by the
     * one-way delay), used only until a real sample exists; a pong then replaces it. Never overwrites samples.
     */
    @Synchronized fun seed(serverTime: Long, localNow: Long) {
        if (samples.isEmpty() && seed == null) seed = serverTime - localNow
    }

    /** Null until a state frame or the first sample. */
    val offsetMs: Long?
        @Synchronized get() {
            if (samples.isEmpty()) return seed
            val kept = if (samples.size > 1) {
                val worst = samples.indices.maxBy { samples[it].rttMs }
                samples.filterIndexed { i, _ -> i != worst }
            } else {
                samples.toList()
            }
            val sorted = kept.map { it.offsetMs }.sorted()
            return sorted[sorted.size / 2]
        }

    fun serverNow(localNow: Long): Long = localNow + (offsetMs ?: 0)

    companion object { const val WINDOW = 5 }
}

object SyncEngine {
    const val SEEK_THRESHOLD_MS = 250L
    const val NUDGE_THRESHOLD_MS = 40L
    const val MAX_RATE_DELTA = 0.02f

    /** 250 ms of drift would ask for 2.5%, so the clamp is reached just inside the seek band. */
    private const val RATE_PER_MS = 0.0001f

    fun decision(actualMs: Long, targetMs: Long, seekInFlight: Boolean): Decision {
        if (seekInFlight) return Decision.None
        val drift = actualMs - targetMs
        val size = abs(drift)
        return when {
            size > SEEK_THRESHOLD_MS -> Decision.Seek(targetMs.coerceAtLeast(0))
            size < NUDGE_THRESHOLD_MS -> Decision.None
            else -> {
                // Ahead (drift > 0) slows down, behind speeds up.
                val delta = (-drift * RATE_PER_MS).coerceIn(-MAX_RATE_DELTA, MAX_RATE_DELTA)
                Decision.Rate(1f + delta)
            }
        }
    }

    /** Where playback should be at [serverNow]: frozen when paused, advancing when playing. */
    fun targetPosition(state: RoomState, serverNow: Long): Long {
        val raw = if (state.playing) state.positionMs + (serverNow - state.at) else state.positionMs
        val duration = state.queue.getOrNull(state.index)?.durationMs?.takeIf { it > 0 }
        return raw.coerceAtLeast(0).let { if (duration != null) it.coerceAtMost(duration) else it }
    }
}
