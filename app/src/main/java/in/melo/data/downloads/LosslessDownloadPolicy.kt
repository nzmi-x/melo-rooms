/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.downloads

import `in`.melo.data.addons.AddonClient
import `in`.melo.data.addons.AddonConfig
import `in`.melo.data.addons.AddonPresets

/** What a stored or resolved copy says about itself. Absent fields are null. */
data class DownloadedQuality(val format: String?, val bitDepth: Int?, val sampleRateHz: Int?)

/**
 * Lossless-first download choices, as pure logic: which add-on to ask next, whether
 * a result is truly lossless, and whether a stored copy should be refreshed later.
 * Nothing here touches the network, the store or the download classes.
 */
class LosslessDownloadPolicy(private val originUrl: String = AddonPresets.ORIGIN_URL) {
    private fun isOrigin(addon: AddonConfig) =
        AddonClient.normalizeBase(addon.url).equals(AddonClient.normalizeBase(originUrl), ignoreCase = true)

    /** Usable add-ons in the order to ask: the origin first, the rest in the listener's order. */
    fun order(addons: List<AddonConfig>): List<AddonConfig> {
        val usable = addons.filter { it.enabled && it.allowDownloads }
        return usable.filter(::isOrigin) + usable.filterNot(::isOrigin)
    }

    /** The next add-on to ask after those in [asked] (by id) had nothing; null when all were asked. */
    fun next(addons: List<AddonConfig>, asked: Set<String>): AddonConfig? =
        order(addons).firstOrNull { it.id !in asked }

    /** True lossless: FLAC with both bit depth and sample rate stated. */
    fun isLossless(quality: DownloadedQuality): Boolean =
        quality.format.equals("flac", ignoreCase = true) && quality.bitDepth != null && quality.sampleRateHz != null

    /** A stored copy that is not true lossless is kept, but marked for the refresh pass. */
    fun isUpgradeable(quality: DownloadedQuality): Boolean = !isLossless(quality)
}
