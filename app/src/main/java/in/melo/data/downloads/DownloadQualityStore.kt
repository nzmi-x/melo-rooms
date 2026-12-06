/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.downloads

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * What a download turned out to be, kept beside Melo's download list rather than in it:
 * where it came from, its format, and whether it is flagged for the lossless refresh.
 */
@Serializable
data class DownloadQualityRecord(
    /** The add-on the file came from, or null for the YouTube Music file. */
    val addonId: String? = null,
    /** The add-on's own id for the recording (the origin's `provider:id` key). */
    val addonKey: String? = null,
    /** Where the bytes sit in the download cache. */
    val cacheKey: String? = null,
    val format: String? = null,
    val bitDepth: Int? = null,
    val sampleRateHz: Int? = null,
    val upgradeable: Boolean = true,
) {
    val quality: DownloadedQuality get() = DownloadedQuality(format, bitDepth, sampleRateHz)
}

/** A JSON file of [DownloadQualityRecord]s by track id, replaced atomically on every change. */
class DownloadQualityStore(private val file: File) {
    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = MapSerializer(String.serializer(), DownloadQualityRecord.serializer())
    private var records: MutableMap<String, DownloadQualityRecord> = load()

    @Synchronized fun get(trackId: String): DownloadQualityRecord? = records[trackId]

    @Synchronized fun all(): Map<String, DownloadQualityRecord> = records.toMap()

    @Synchronized fun upgradeable(): Map<String, DownloadQualityRecord> = records.filterValues { it.upgradeable }

    @Synchronized fun put(trackId: String, record: DownloadQualityRecord) { records[trackId] = record; save() }

    @Synchronized fun remove(trackId: String) { if (records.remove(trackId) != null) save() }

    private fun load(): MutableMap<String, DownloadQualityRecord> =
        runCatching { json.decodeFromString(serializer, file.readText()).toMutableMap() }.getOrDefault(mutableMapOf())

    private fun save() {
        val temp = File(file.parentFile, file.name + ".tmp")
        temp.writeText(json.encodeToString(serializer, records))
        Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }
}
