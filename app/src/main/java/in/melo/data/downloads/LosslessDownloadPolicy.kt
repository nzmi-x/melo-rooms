/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.downloads

import `in`.melo.data.addons.AddonConfig
import `in`.melo.data.addons.AddonPresets
import `in`.melo.data.addons.ResolvedStream
import `in`.melo.data.addons.StreamFormat

/** What a kept copy says about itself. Absent fields are null; [format] is the stated codec, or `lossless`/`lossy`. */
data class DownloadedQuality(val format: String?, val bitDepth: Int?, val sampleRateHz: Int?)

/**
 * Lossless-first download choices, as pure logic: which add-ons a download asks and in what
 * order, and whether what came back may be recorded as lossless. Nothing here touches the
 * network, the store or the download manager.
 */
class LosslessDownloadPolicy(private val originUrl: String = AddonPresets.ORIGIN_URL) {
    fun isOrigin(addon: AddonConfig): Boolean = AddonPresets.same(addon.url, originUrl)

    /**
     * The add-ons a download may be kept from, in the order to ask: only enabled ones whose manifest
     * allows downloads, the origin first, the rest in the listener's order.
     */
    fun order(addons: List<AddonConfig>): List<AddonConfig> {
        val usable = addons.filter { it.enabled && it.allowDownloads }
        return usable.filter(::isOrigin) + usable.filterNot(::isOrigin)
    }

    /** What an add-on's answer is, from what it stated; a YouTube Music file ([stream] null) states nothing. */
    fun qualityOf(stream: ResolvedStream?): DownloadedQuality =
        if (stream == null) DownloadedQuality(null, null, null) else qualityOf(stream.format, stream.stream.statedCodec)

    fun qualityOf(format: StreamFormat, codec: String?): DownloadedQuality = DownloadedQuality(
        format = codec?.trim()?.lowercase()?.ifBlank { null } ?: when (format.isLossless) { true -> "lossless"; false -> "lossy"; null -> null },
        bitDepth = format.bitDepth?.takeIf { format.isLossless == true && it > 0 },
        sampleRateHz = format.sampleRateHz?.takeIf { format.isLossless == true && it > 0 },
    )

    /**
     * True lossless: a lossless codec (or an add-on's plain "lossless") with both bit depth and sample
     * rate stated. A lossy fallback, or a lossless claim with nothing measured behind it, is not.
     */
    fun isLossless(quality: DownloadedQuality): Boolean {
        val format = quality.format?.lowercase() ?: return false
        return LOSSLESS_FORMATS.any { format.startsWith(it) } && (quality.bitDepth ?: 0) > 0 && (quality.sampleRateHz ?: 0) > 0
    }

    /** A copy that is not true lossless is kept, but recorded as one a later lossless download may replace. */
    fun isUpgradeable(quality: DownloadedQuality): Boolean = !isLossless(quality)

    private companion object {
        val LOSSLESS_FORMATS = listOf("flac", "alac", "wav", "pcm", "aiff", "wavpack", "ape", "lossless")
    }
}
