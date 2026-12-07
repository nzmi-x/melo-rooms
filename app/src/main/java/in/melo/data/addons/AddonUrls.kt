/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.addons

/** How two add-on addresses are told to be the same add-on. */
object AddonUrls {
    /**
     * Trimmed; scheme and host lowercased; a trailing slash (or a pasted `manifest.json`) dropped;
     * the path, which holds the token, kept exactly; query and fragment ignored.
     */
    fun key(url: String): String {
        val noTail = url.trim().substringBefore('#').substringBefore('?').trimEnd('/')
        val trimmed = noTail.let {
            if (it.endsWith("/manifest.json", ignoreCase = true)) it.dropLast("/manifest.json".length).trimEnd('/') else it
        }
        val split = trimmed.indexOf("://")
        if (split < 0) return trimmed
        val scheme = trimmed.substring(0, split).lowercase()
        val rest = trimmed.substring(split + 3)
        val slash = rest.indexOf('/')
        val host = (if (slash < 0) rest else rest.substring(0, slash)).lowercase()
        val path = if (slash < 0) "" else rest.substring(slash)
        return "$scheme://$host$path"
    }

    fun same(a: String, b: String) = key(a) == key(b)

    /**
     * Whether both addresses are the same service under different tokens: one scheme and host, and
     * both paths under [prefix] (`/addon/<token>`). The token is the only thing that may differ.
     */
    fun sameService(a: String, b: String, prefix: String = "/addon/"): Boolean {
        fun parts(url: String): Pair<String, String>? {
            val k = key(url)
            val split = k.indexOf("://")
            if (split < 0) return null
            val rest = k.substring(split + 3)
            val slash = rest.indexOf('/')
            if (slash < 0) return null
            return (k.substring(0, split) + "://" + rest.substring(0, slash)) to rest.substring(slash)
        }
        val x = parts(a) ?: return false
        val y = parts(b) ?: return false
        return x.first == y.first && x.second.startsWith(prefix) && y.second.startsWith(prefix)
    }

    fun hostOf(url: String): String = key(url).substringAfter("://").substringBefore('/')
}
