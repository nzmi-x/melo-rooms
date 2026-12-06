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
import `in`.melo.data.addons.ResolvedStream

/** The add-on file chosen for a download, with the quality it states. */
data class PickedSource<T>(val addon: AddonConfig, val result: T)

/**
 * Applies [LosslessDownloadPolicy] to a download: ask the origin first, then each next
 * add-on in order, until one holds the track. [ask] answers null when an add-on does not.
 */
suspend fun <T : Any> LosslessDownloadPolicy.pickSource(
    addons: List<AddonConfig>,
    ask: suspend (AddonConfig) -> T?,
): PickedSource<T>? {
    val asked = mutableSetOf<String>()
    while (true) {
        val addon = next(addons, asked) ?: return null
        asked += addon.id
        ask(addon)?.let { return PickedSource(addon, it) }
    }
}

/** What a resolved add-on stream says about itself, for the policy. */
fun qualityOf(stream: ResolvedStream): DownloadedQuality {
    val s = stream.stream
    val format = s.statedCodec ?: s.statedContainer
        ?: s.url.substringBefore('?').substringAfterLast('.', "").lowercase().takeIf { it.length in 2..5 }
    return DownloadedQuality(format, stream.format.bitDepth, stream.format.sampleRateHz)
}
