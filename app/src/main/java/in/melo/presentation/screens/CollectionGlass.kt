/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.presentation.screens

import android.os.Build

/**
 * What a collection page's glass costs while its list scrolls. Recording the list for the folded
 * bar to frost re-samples every row each frame, which a long playlist or album cannot afford; the
 * cover's edge blur is drawn once from the picture and costs nothing per frame, so it stays.
 */
internal data class CollectionGlass(
    /** The list is recorded as a live backdrop for the folded bar; otherwise the bar is drawn in the page colour. */
    val recordsList: Boolean,
    /** The cover's lower edge melts into the page. */
    val softensCoverEdge: Boolean,
) {
    companion object {
        fun of(liveBackdrop: Boolean, blurAllowed: Boolean, sdk: Int = Build.VERSION.SDK_INT) = CollectionGlass(
            recordsList = liveBackdrop && blurAllowed,
            softensCoverEdge = blurAllowed && sdk >= Build.VERSION_CODES.S,
        )
    }
}
