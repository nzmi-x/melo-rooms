/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data

/** One second of frames: how many were drawn, how many took longer than 16.6 ms and than 33 ms, and the longest. */
data class JankSecond(val frames: Int = 0, val over16: Int = 0, val over33: Int = 0, val worstMs: Int = 0)

/**
 * Counts slow frames from Choreographer frame times. It holds no Android types and is fed by the
 * pipeline sheet only while that sheet is open, so it costs nothing otherwise.
 *
 * A frame's cost is the gap since the previous frame time. The 16.6 ms and 33 ms marks are given
 * 1.5 ms of slack, because at 60 Hz every healthy gap is 16.67 ms and would otherwise all count;
 * over16 means "missed at least one 60 Hz vsync", over33 "missed at least two".
 */
class FrameJank(private val slackMs: Double = 1.5) {
    private var last = 0L
    private var windowStart = 0L
    private var frames = 0
    private var over16 = 0
    private var over33 = 0
    private var worst = 0.0

    /** Takes one frame time in nanoseconds; returns the finished second when one just ended, else null. */
    fun onFrame(frameTimeNanos: Long): JankSecond? {
        if (last == 0L) { last = frameTimeNanos; windowStart = frameTimeNanos; return null }
        val gapMs = (frameTimeNanos - last) / 1_000_000.0
        last = frameTimeNanos
        frames++
        if (gapMs > 16.6 + slackMs) over16++
        if (gapMs > 33.0 + slackMs) over33++
        if (gapMs > worst) worst = gapMs
        if (frameTimeNanos - windowStart < 1_000_000_000L) return null
        val second = JankSecond(frames, over16, over33, worst.toInt())
        windowStart = frameTimeNanos; frames = 0; over16 = 0; over33 = 0; worst = 0.0
        return second
    }
}
