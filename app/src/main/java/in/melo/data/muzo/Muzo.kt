/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.muzo

import android.content.Context
import android.util.Log
import androidx.core.content.edit
import `in`.melo.data.addons.AddonClient
import `in`.melo.data.addons.AddonConfig
import `in`.melo.data.addons.AddonQualityOption
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.update
import java.time.LocalDate
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** The listener's Muzo Data setup. The key is personal, so it stays on the device and out of backups. */
data class MuzoSettings(
    val apiKey: String = "",
    val enabled: Boolean = false,
    /** The `quality` value picked, or null for the add-on's first option. */
    val pickedQuality: String? = null,
    /** Local date (yyyy-MM-dd) the daily quota ran out, or "" when it has not. */
    val quotaExhaustedOn: String = "",
) {
    val hasKey: Boolean get() = Muzo.isValidKey(apiKey)
    val active: Boolean get() = enabled && hasKey
}

/** What `/usage` says about a key. */
sealed interface MuzoKeyCheck {
    /** The key works; [remaining] and [limit] are today's searches, when the server says. */
    data class Works(val remaining: Int?, val limit: Int?) : MuzoKeyCheck
    data object Rejected : MuzoKeyCheck
    data object Unreachable : MuzoKeyCheck
}

/**
 * Muzo Data, as a built-in add-on: the listener enters only their own API key, and Melo
 * builds the add-on address from it. Lossless FLAC or 256 kbps AAC, asked after the
 * listener's own add-ons; searches count against the key's daily quota.
 */
object Muzo {
    const val ID = "muzo"
    const val NAME = "Muzo"
    private const val TAG = "MeloMuzo"
    private const val ADDON_HOST = "https://melo-addon.kouzu.in"
    const val CONSOLE_URL = "https://data.kouzu.in/console"
    private const val PREFS = "melo_muzo"

    private val KEY_PATTERN = Regex("^muzo_[A-Za-z0-9_]{8,200}$")

    /** What the add-on's manifest offers; the first is its default. */
    val QUALITY_OPTIONS = listOf(
        AddonQualityOption("lossless", "Lossless (FLAC, up to 24-bit)"),
        AddonQualityOption("high", "High (AAC 256 kbps)"),
    )

    fun isValidKey(key: String): Boolean = KEY_PATTERN.matches(key.trim())

    /** The add-on address for [key]: the key is the first path segment. */
    fun addonUrl(key: String): String = "$ADDON_HOST/${key.trim()}"

    private var prefs: android.content.SharedPreferences? = null
    private val _settings = MutableStateFlow(MuzoSettings())
    val settings: StateFlow<MuzoSettings> = _settings.asStateFlow()

    fun init(context: Context) {
        if (prefs != null) return
        synchronized(this) {
            if (prefs != null) return
            val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            _settings.value = MuzoSettings(
                apiKey = p.getString("apiKey", null).orEmpty(),
                enabled = p.getBoolean("enabled", false),
                pickedQuality = p.getString("quality", null),
                quotaExhaustedOn = p.getString("quotaExhaustedOn", null).orEmpty(),
            )
            prefs = p
        }
    }

    private val mutableQuotaNotice = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    /** Fires once when the daily quota runs out, for a snackbar. */
    val quotaNotice: SharedFlow<Unit> = mutableQuotaNotice.asSharedFlow()

    /** True when [settings] already recorded today's quota running out. Pure seam for tests. */
    fun isQuotaExhaustedToday(settings: MuzoSettings, today: String = LocalDate.now().toString()): Boolean =
        settings.quotaExhaustedOn == today && today.isNotBlank()

    /** Marks today's quota spent: later Muzo calls are skipped (no retry-sleep) until tomorrow. */
    fun markQuotaExhausted(today: String = LocalDate.now().toString()) {
        if (_settings.value.quotaExhaustedOn == today) return
        save { it.copy(quotaExhaustedOn = today) }
        mutableQuotaNotice.tryEmit(Unit)
    }

    /** Stands in for an add-on in the resolver while switched on with a key; never stored with the listener's add-ons. */
    fun config(): AddonConfig? {
        val s = _settings.value.takeIf { it.active && !isQuotaExhaustedToday(it) } ?: return null
        return AddonConfig(
            id = ID,
            url = addonUrl(s.apiKey),
            name = NAME,
            pickedQuality = s.pickedQuality?.takeIf { picked -> QUALITY_OPTIONS.any { it.value == picked } },
            qualityOptions = QUALITY_OPTIONS,
            allowDownloads = true,
        )
    }

    fun setKey(key: String) = save { it.copy(apiKey = key.trim(), enabled = true) }

    fun removeKey() = save { it.copy(apiKey = "", enabled = false) }

    fun setEnabled(on: Boolean) = save { it.copy(enabled = on && it.hasKey) }

    fun setQuality(value: String?) = save { it.copy(pickedQuality = value) }

    private fun save(transform: (MuzoSettings) -> MuzoSettings) {
        _settings.update(transform)
        val s = _settings.value
        prefs?.edit {
            putString("apiKey", s.apiKey)
            putBoolean("enabled", s.enabled)
            putString("quality", s.pickedQuality)
            putString("quotaExhaustedOn", s.quotaExhaustedOn)
        }
    }

    private val client by lazy { AddonClient.client.newBuilder().callTimeout(15, TimeUnit.SECONDS).build() }

    /** Asks the add-on whether [key] works, and how many searches it has left today. */
    suspend fun check(key: String): MuzoKeyCheck = withContext(Dispatchers.IO) {
        val request = Request.Builder().url("${addonUrl(key)}/usage")
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .build()
        runCatching {
            client.newCall(request).execute().use { response ->
                when {
                    response.code == 401 || response.code == 403 -> MuzoKeyCheck.Rejected
                    !response.isSuccessful -> { Log.w(TAG, "usage: HTTP ${response.code}"); MuzoKeyCheck.Unreachable }
                    else -> {
                        val json = runCatching { JSONObject(response.body?.string().orEmpty()) }.getOrNull()
                        MuzoKeyCheck.Works(
                            remaining = json?.optInt("remainingToday", -1)?.takeIf { it >= 0 },
                            limit = json?.optInt("dailyLimit", -1)?.takeIf { it > 0 },
                        )
                    }
                }
            }
        }.onFailure { Log.w(TAG, "usage: ${it.javaClass.simpleName}") }.getOrDefault(MuzoKeyCheck.Unreachable)
    }
}
