/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.presentation.utils

import android.view.Choreographer
import `in`.melo.data.FrameJank
import `in`.melo.data.JankSecond
import `in`.melo.data.PerfCounters
import `in`.melo.data.PerfSecond
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** The last second, and everything since the capture began. */
data class PerfReport(
    val jank: JankSecond = JankSecond(),
    val perf: PerfSecond = PerfSecond(),
    val seconds: Int = 0,
    val over16: Int = 0,
    val over33: Int = 0,
    val rows: Int = 0,
    val launches: Int = 0,
)

/**
 * Frame, row-composition and launch counting. The pipeline sheet is modal, so a playlist cannot be
 * scrolled while it is open: opening the sheet starts a capture that keeps running for
 * [TAIL_SECONDS] after it closes, and the sheet shows the result on the next open. Before the
 * first open, and after the tail, nothing runs and no counter counts.
 */
object PerfCapture {
    const val TAIL_SECONDS = 60
    private val _report = MutableStateFlow(PerfReport())
    val report: StateFlow<PerfReport> = _report.asStateFlow()

    private var running = false
    private var sheetOpen = false
    private var closedAtSecond = 0

    /** The sheet appeared (true) or went away (false); call on the main thread. */
    fun sheet(open: Boolean) {
        sheetOpen = open
        if (open) start() else closedAtSecond = _report.value.seconds
    }

    private fun start() {
        if (running) return
        running = true
        _report.value = PerfReport()
        PerfCounters.drain()
        PerfCounters.enabled = true
        val meter = FrameJank()
        val choreographer = Choreographer.getInstance()
        val callback = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                meter.onFrame(frameTimeNanos)?.let { jank ->
                    val perf = PerfCounters.drain()
                    _report.update {
                        PerfReport(jank, perf, it.seconds + 1, it.over16 + jank.over16, it.over33 + jank.over33,
                            it.rows + perf.rows, it.launches + perf.launches)
                    }
                }
                if (!sheetOpen && _report.value.seconds - closedAtSecond >= TAIL_SECONDS) {
                    running = false
                    PerfCounters.enabled = false
                    return
                }
                choreographer.postFrameCallback(this)
            }
        }
        choreographer.postFrameCallback(callback)
    }
}

/** [kotlinx.coroutines.launch] that counts itself for the pipeline sheet's capture. */
fun kotlinx.coroutines.CoroutineScope.launchCounted(
    site: `in`.melo.data.LaunchSite,
    block: suspend kotlinx.coroutines.CoroutineScope.() -> Unit,
): kotlinx.coroutines.Job { PerfCounters.launched(site); return launch(block = block) }
