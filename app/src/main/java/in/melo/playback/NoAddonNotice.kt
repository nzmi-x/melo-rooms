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

/**
 * Lossless was asked for (the Lossless rung while a YouTube Music copy plays, an upgrade by hand,
 * or a Lossless download) and no add-on can supply it. Instead of quietly playing or keeping the
 * Opus copy, the app says so: in the log every time, on screen once per launch.
 */
object NoAddonNotice {
    private val mutableEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    /** Fires at most once per launch, for a snackbar. */
    val events: SharedFlow<Unit> = mutableEvents.asSharedFlow()

    @Volatile private var announced = false
    internal var warn: (String) -> Unit = { runCatching { android.util.Log.w("MeloAddons", it) } }
    internal var diagnostics: (String) -> Unit = { runCatching { `in`.melo.data.diagnostics.DiagnosticLog.record("addons", it) } }

    /**
     * The check a lossless request starts with: true when some source can be asked; false (and loud)
     * when none can, so the caller stops there rather than finding nothing in silence.
     */
    fun check(anySource: Boolean, asking: String): Boolean {
        if (anySource) return true
        warn("$asking: lossless requested but no add-on is configured; nothing to ask")
        diagnostics("$asking with no add-on configured")
        if (!announced) { announced = true; mutableEvents.tryEmit(Unit) }
        return false
    }

    internal fun resetForTest() { announced = false }
}
