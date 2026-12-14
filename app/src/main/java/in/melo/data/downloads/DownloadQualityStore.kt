/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.downloads

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * What a download turned out to be, kept beside the download index rather than in it: where it
 * came from, what it stated, and whether it counts as lossless. Written once the request is made,
 * from what the add-on said, so a lossy fallback is never recorded as lossless.
 */
@Serializable
data class DownloadQualityRecord(
    /** The add-on the file came from, or null for the YouTube Music file. */
    val addonId: String? = null,
    val format: String? = null,
    val bitDepth: Int? = null,
    val sampleRateHz: Int? = null,
    val lossless: Boolean = false,
) {
    val quality: DownloadedQuality get() = DownloadedQuality(format, bitDepth, sampleRateHz)

    companion object {
        /** The record for a file from [addonId] (null: YouTube Music) of [quality], judged by [policy]. */
        fun of(addonId: String?, quality: DownloadedQuality, policy: LosslessDownloadPolicy = LosslessDownloadPolicy()) =
            DownloadQualityRecord(addonId, quality.format, quality.bitDepth, quality.sampleRateHz, lossless = policy.isLossless(quality))
    }
}

/** A JSON file of [DownloadQualityRecord]s by track id, replaced whole on every change. */
class DownloadQualityStore(private val file: File) {
    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = MapSerializer(String.serializer(), DownloadQualityRecord.serializer())
    private val records: MutableMap<String, DownloadQualityRecord> = load()

    @Synchronized fun get(trackId: String): DownloadQualityRecord? = records[trackId]

    @Synchronized fun all(): Map<String, DownloadQualityRecord> = records.toMap()

    /** The downloads a later lossless download may replace: everything not recorded as lossless. */
    @Synchronized fun upgradeable(): Set<String> = records.filterValues { !it.lossless }.keys.toSet()

    @Synchronized fun put(trackId: String, record: DownloadQualityRecord) { records[trackId] = record; save() }

    @Synchronized fun remove(trackIds: Collection<String>) { if (records.keys.removeAll(trackIds.toSet())) save() }

    @Synchronized fun clear() { if (records.isNotEmpty()) { records.clear(); save() } }

    private fun load(): MutableMap<String, DownloadQualityRecord> =
        runCatching { json.decodeFromString(serializer, file.readText()).toMutableMap() }.getOrDefault(mutableMapOf())

    private fun save() {
        file.parentFile?.mkdirs()
        val temp = File(file.parentFile, file.name + ".tmp")
        temp.writeText(json.encodeToString(serializer, records))
        Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    companion object {
        @Volatile private var instance: DownloadQualityStore? = null

        fun get(context: Context): DownloadQualityStore = instance ?: synchronized(this) {
            instance ?: DownloadQualityStore(File(context.applicationContext.noBackupFilesDir, "download-quality.json")).also { instance = it }
        }
    }
}
