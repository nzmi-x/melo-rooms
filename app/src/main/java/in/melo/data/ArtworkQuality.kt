/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data

import kotlin.math.roundToInt

/**
 * The long side a resizable cover is asked for at. Wider than any phone's full-width cover, so a
 * cover is never stretched on screen; images are still decoded at the size they are drawn.
 */
internal const val ARTWORK_PX = 1200

/** A cover drawn at most this many pixels on its long side is asked for at [THUMBNAIL_PX], not at [ARTWORK_PX]. */
internal const val THUMBNAIL_PX = 300

private val SIZE_PART = Regex("([whs])(\\d+)")
private val SAAVN_SMALL = Regex("-(?:150x150|50x50)\\.(jpg|jpeg|png|webp)$", RegexOption.IGNORE_CASE)

/**
 * [url] at the highest quality its service serves, whichever list it was read from: a 120 px
 * history thumbnail and a 544 px feed cover of the same album both come out as one sharp picture.
 * Addresses from services without size variants come back unchanged.
 */
fun highestArtwork(url: String): String {
    val host = url.substringAfter("://", "").substringBefore('/').lowercase()
    return when {
        host.endsWith("googleusercontent.com") || host.endsWith("ggpht.com") -> largestGoogleImage(url)
        host == "i.scdn.co" -> largestSpotifyImage(url) ?: url
        host.endsWith("saavncdn.com") -> url.replace(SAAVN_SMALL, "-500x500.$1")
        else -> url
    }
}

/**
 * [url] for a cover drawn [drawnPx] pixels on its long side (null when unknown): a list thumbnail
 * (up to [THUMBNAIL_PX]) takes the 300 px copy, since a 1200 px YouTube or 640 px Spotify
 * picture is downloaded, cached and decoded in full for a 50 dp row. Anything larger, or of unknown
 * size, takes [highestArtwork] as before.
 */
fun artworkForSize(url: String, drawnPx: Int?): String {
    if (drawnPx == null || drawnPx <= 0 || drawnPx > THUMBNAIL_PX) return highestArtwork(url)
    val host = url.substringAfter("://", "").substringBefore('/').lowercase()
    return when {
        host.endsWith("googleusercontent.com") || host.endsWith("ggpht.com") -> largestGoogleImage(url, THUMBNAIL_PX)
        host == "i.scdn.co" -> thumbnailSpotifyImage(url)
        else -> highestArtwork(url)
    }
}

/** The 300 px copy of a Spotify album cover; other Spotify images (artists, mosaics) keep their size. */
private fun thumbnailSpotifyImage(url: String): String {
    val (family, size, hash) = SPOTIFY_IMAGE_URL.matchEntire(url)?.destructured ?: return url
    return if (family == "ab67616d" && size in setOf("0000b273", "00004851", "00001e02")) "https://i.scdn.co/image/${family}00001e02$hash" else url
}

/**
 * Google's image servers take the size after the last `=`, as `w544-h544-…` or `s120-…`. The size
 * is scaled up to [ARTWORK_PX] on its long side with the shape kept, so a wide artist banner stays
 * wide; the other options (crop, quality, format) are kept as they were. `s0`, the original, is left.
 */
private fun largestGoogleImage(url: String, target: Int = ARTWORK_PX): String {
    val eq = url.lastIndexOf('=')
    if (eq < 0 || eq < url.indexOf("://")) return url
    val parts = url.substring(eq + 1).split('-')
    val sizes = parts.mapNotNull { SIZE_PART.matchEntire(it)?.groupValues?.get(2)?.toIntOrNull() }
    val longSide = sizes.maxOrNull() ?: return url
    if (longSide == 0 || longSide >= target) return url
    val scale = target.toDouble() / longSide
    val bigger = parts.map { part ->
        SIZE_PART.matchEntire(part)?.let { "${it.groupValues[1]}${(it.groupValues[2].toInt() * scale).roundToInt()}" } ?: part
    }
    return url.substring(0, eq + 1) + bigger.joinToString("-")
}
