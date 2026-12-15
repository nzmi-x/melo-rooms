/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.warm

import android.content.Context
import androidx.core.content.edit
import `in`.melo.data.Music
import `in`.melo.data.MusicKind
import `in`.melo.data.NetworkMonitor
import `in`.melo.data.addons.AddonClient
import `in`.melo.data.isLocalTrack
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** The app's one [Warmer], on a background scope of its own, and its "Prefetch my playlists" switch (on by default). */
object WarmHost {
    private const val PREFS = "melo_warm"
    private const val KEY_ENABLED = "prefetch_playlists"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val api = HttpWarmApi({ method, url, body ->
        withContext(Dispatchers.IO) {
            val request = Request.Builder().url(url)
                .method(method, body?.toRequestBody("application/json".toMediaType())).build()
            AddonClient.client.newCall(request).execute().use { it.code to it.body?.string().orEmpty() }
        }
    })
    private var prefs: android.content.SharedPreferences? = null
    private val mutableEnabled = MutableStateFlow(true)
    val enabled: StateFlow<Boolean> = mutableEnabled.asStateFlow()
    private val warmer = Warmer(scope, api, { mutableEnabled.value }, { NetworkMonitor.online.value })

    @Synchronized fun init(context: Context) {
        prefsContext = context.applicationContext
        if (prefs != null) return
        prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).also {
            mutableEnabled.value = it.getBoolean(KEY_ENABLED, true)
        }
    }

    fun setEnabled(on: Boolean) {
        prefs?.edit { putBoolean(KEY_ENABLED, on) }
        mutableEnabled.value = on
    }

    /** The origin's own status line; null when it cannot say. */
    suspend fun status(): WarmStatus? = api.status()

    /** Warm base follows the origin add-on entry: no warming when it is disabled or removed. */
    private fun originEnabled(context: Context?): Boolean {
        val ctx = prefsContext ?: context ?: return true
        return `in`.melo.data.addons.AddonStore.get(ctx).addons.value.any {
            it.enabled && `in`.melo.data.addons.AddonPresets.isOrigin(it)
        }
    }
    private var prefsContext: Context? = null

    /** A playlist or album page showed [tracks]. */
    fun opened(tracks: List<Music>) {
        if (!originEnabled(null)) return
        warmer.opened(tracks.mapNotNull(::warmTrack))
    }

    /** The library's saved songs, once they are known. */
    fun sweep(saved: List<Music>) {
        if (!originEnabled(null)) return
        warmer.sweep(saved.mapNotNull(::warmTrack))
    }

    /** Only a real catalogue track becomes metadata; a playlist row or a device file does not. Blank artist rows are skipped client-side. */
    fun warmTrack(m: Music): WarmTrack? =
        if (m.kind != MusicKind.Track || m.isLocalTrack || m.title.isBlank() || m.subtitle.isBlank()) null
        else WarmTrack(m.title, m.subtitle, m.album, m.durationMs.toLong())
}
