/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.addons

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** HTTP calls the app has made to add-ons and the origin since the counter was last reset. */
data class AddonCalls(
    val search: Int = 0,
    val stream: Int = 0,
    val manifest: Int = 0,
    val match: Int = 0,
    val warm: Int = 0,
    val other: Int = 0,
) {
    val total: Int get() = search + stream + manifest + match + warm + other
}

/** The debug counter behind the pipeline sheet's "Add-on calls" line: every add-on or origin request passes [record]. */
object AddonTraffic {
    private val _calls = MutableStateFlow(AddonCalls())
    val calls: StateFlow<AddonCalls> = _calls.asStateFlow()

    /** Counts one request to [url]. Only the path decides the kind; nothing of the URL is kept. */
    fun record(url: String) {
        val path = url.substringBefore('?').substringAfter("://").substringAfter('/', "")
        _calls.update { c ->
            when {
                "/warm" in "/$path" -> c.copy(warm = c.warm + 1)
                "/match" in "/$path" -> c.copy(match = c.match + 1)
                "/stream/" in "/$path" || path.startsWith("stream") -> c.copy(stream = c.stream + 1)
                "/search" in "/$path" -> c.copy(search = c.search + 1)
                path.endsWith("manifest.json") -> c.copy(manifest = c.manifest + 1)
                else -> c.copy(other = c.other + 1)
            }
        }
    }

    fun reset() { _calls.value = AddonCalls() }
}
