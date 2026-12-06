/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.downloads

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject

/** The origin's answer to `POST /upgrade/{key}`. [to] is the best copy it now holds. */
data class UpgradeResult(val upgraded: Boolean, val to: DownloadedQuality?) {
    companion object {
        private val PAIR = Regex("""(\d{1,2})\s*(?:-?\s*bit)?\s*/\s*([\d.]+)""", RegexOption.IGNORE_CASE)

        /** `{upgraded, from, to}` where `to` is an object (`bitDepth`, `sampleRate`) or text such as `24/88.2`. */
        fun parse(body: String): UpgradeResult? = runCatching {
            val obj = Json.parseToJsonElement(body).jsonObject
            val upgraded = (obj["upgraded"] as? JsonPrimitive)?.booleanOrNull ?: return null
            UpgradeResult(upgraded, quality(obj["to"]))
        }.getOrNull()

        private fun quality(element: JsonElement?): DownloadedQuality? = when (element) {
            is JsonObject -> {
                val rate = (element["sampleRate"] as? JsonPrimitive)?.doubleOrNull
                    ?: (element["sampleRateHz"] as? JsonPrimitive)?.doubleOrNull
                DownloadedQuality(
                    format = (element["format"] as? JsonPrimitive)?.contentOrNull ?: "flac",
                    bitDepth = (element["bitDepth"] as? JsonPrimitive)?.doubleOrNull?.toInt(),
                    sampleRateHz = rate?.let { if (it < 1000) (it * 1000).toInt() else it.toInt() },
                )
            }
            is JsonPrimitive -> PAIR.find(element.content)?.let { m ->
                val rate = m.groupValues[2].toDoubleOrNull()
                DownloadedQuality("flac", m.groupValues[1].toIntOrNull(), rate?.let { if (it < 1000) (it * 1000).toInt() else it.toInt() })
            }
            else -> null
        }
    }
}

interface UpgradeOrigin {
    /** Asks the origin to re-resolve [key]. Throws on transport trouble. */
    suspend fun upgrade(key: String): UpgradeResult
}

/** Puts the origin's improved copy in place of the stored file; false leaves the old file as it was. */
fun interface FileReplacer {
    suspend fun replace(trackId: String, record: DownloadQualityRecord, to: DownloadedQuality): Boolean
}

data class RefreshReport(
    val upgraded: Int = 0,
    val stillLossy: Int = 0,
    val failed: Int = 0,
    val lowSpace: Boolean = false,
)

/**
 * "Refresh lossless": walks the entries flagged upgradeable, asks the origin to upgrade
 * each, and on success swaps the file and updates the stored quality. Only entries whose
 * file came from the origin (`originAddonId`) have a key the origin can upgrade; the rest count as still lossy.
 */
class LosslessRefresher(
    private val store: DownloadQualityStore,
    private val origin: UpgradeOrigin,
    private val replacer: FileReplacer,
    private val originAddonId: () -> String?,
    private val freeBytes: () -> Long,
    private val policy: LosslessDownloadPolicy = LosslessDownloadPolicy(),
) {
    suspend fun run(): RefreshReport {
        if (freeBytes() < MIN_FREE_BYTES) return RefreshReport(lowSpace = true)
        var upgraded = 0; var still = 0; var failed = 0
        for ((trackId, record) in store.upgradeable()) {
            val key = record.addonKey
            if (key == null || record.addonId == null || record.addonId != originAddonId()) { still++; continue }
            try {
                val result = origin.upgrade(key)
                val to = result.to
                if (result.upgraded && to != null && policy.isLossless(to) && replacer.replace(trackId, record, to)) {
                    store.put(trackId, record.copy(format = to.format, bitDepth = to.bitDepth, sampleRateHz = to.sampleRateHz, upgradeable = false))
                    upgraded++
                } else {
                    still++
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failed++; still++
            }
        }
        return RefreshReport(upgraded, still, failed)
    }

    companion object { const val MIN_FREE_BYTES = 2L * 1024 * 1024 * 1024 }
}
