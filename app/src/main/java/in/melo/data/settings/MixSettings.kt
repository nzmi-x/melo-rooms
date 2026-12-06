/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.settings

import android.content.Context
import `in`.melo.data.preferences.SettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/**
 * Live state for crossfade and AutoMix, read by the playback engine and the player screen.
 * The three choices the user makes are mirrored from [SettingsStore], which keeps them saved;
 * everything else describes the transition playing now.
 */
object MixSettings {
    /** Seconds of plain crossfade, 0 for none. */
    val crossfadeSeconds = MutableStateFlow(0)

    /** AutoMix on: transitions are planned from each track's analysis. */
    val smartFadeEnabled = MutableStateFlow(false)

    val automixPerformanceMode = MutableStateFlow(AutomixPerformanceMode.BALANCED)

    /** Melo plays at normal speed; kept so the transition planner can account for a change of tempo. */
    val playbackSpeed = MutableStateFlow(1.0f)

    val smartMixInProgress = MutableStateFlow(false)
    val smartMixBlend = MutableStateFlow<MixBlend?>(null)
    val smartMixView = MutableStateFlow<MixTransitionView?>(null)
    val smartMixProgress = MutableStateFlow(0f)
    val smartMixPreview = MutableStateFlow<MixTransitionView?>(null)
    val mixViewOpen = MutableStateFlow(false)
    val smartAnalysis = MutableStateFlow(SmartAnalysis())
    val automixDetail = MutableStateFlow<String?>(null)
    val smartTransitionWindow = MutableStateFlow<TransitionWindow?>(null)

    @Volatile private var bound = false

    /** Follows the saved settings from now on. Safe to call from every entry point. */
    fun bind(context: Context) {
        if (bound) return
        synchronized(this) {
            if (bound) return
            bound = true
        }
        val store = SettingsStore.get(context.applicationContext)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        applySettings(store.settings.value)
        scope.launch { store.settings.drop(1).collect { applySettings(it) } }
    }

    /** True while a room is joined: the room owns timing, so the user's mix settings are held off, not changed. */
    @Volatile private var roomOwnsTiming = false
    @Volatile private var saved: `in`.melo.data.preferences.AppSettings? = null

    /** Mirrors [s] into the live flows; crossfade and AutoMix read as off while a room is joined. */
    fun applySettings(s: `in`.melo.data.preferences.AppSettings) {
        saved = s
        crossfadeSeconds.value = if (roomOwnsTiming) 0 else s.crossfadeSeconds.coerceIn(0, MAX_CROSSFADE_SECONDS)
        smartFadeEnabled.value = !roomOwnsTiming && s.automixEnabled
        automixPerformanceMode.value = AutomixPerformanceMode.entries.firstOrNull { it.name == s.automixPerformance }
            ?: AutomixPerformanceMode.BALANCED
    }

    /**
     * Joining a room turns crossfade and AutoMix off for the session; leaving restores what the user
     * saved (their stored settings are never written). Bit-perfect already bypasses both, so it needs no case here.
     */
    fun setRoomOwnsTiming(on: Boolean) {
        roomOwnsTiming = on
        saved?.let(::applySettings)
    }

    const val MAX_CROSSFADE_SECONDS = 12
}
