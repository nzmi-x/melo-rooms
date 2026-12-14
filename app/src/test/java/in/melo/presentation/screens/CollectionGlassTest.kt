/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.presentation.screens

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class CollectionGlassTest {
    @Test fun withoutALiveBackdropTheListIsNeverRecordedButTheCoverEdgeStaysSoft() {
        val glass = CollectionGlass.of(liveBackdrop = false, blurAllowed = true, sdk = 34)
        assertFalse(glass.recordsList)
        assertTrue(glass.softensCoverEdge)
    }

    @Test fun aLiveBackdropRecordsOnlyWhereBlurIsAllowed() {
        assertTrue(CollectionGlass.of(liveBackdrop = true, blurAllowed = true, sdk = 34).recordsList)
        assertEquals(CollectionGlass(recordsList = false, softensCoverEdge = false), CollectionGlass.of(true, blurAllowed = false, sdk = 34))
    }

    @Test fun theCoverEdgeBlurNeedsAndroid12() {
        assertFalse(CollectionGlass.of(false, blurAllowed = true, sdk = 30).softensCoverEdge)
        assertTrue(CollectionGlass.of(false, blurAllowed = true, sdk = 31).softensCoverEdge)
    }

    /** The playlist and album pages are the long scrolling lists: both turn the live backdrop off. */
    @Test fun playlistAndAlbumPagesDoNotRecordTheirList() {
        val screens = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }.resolve("in/melo/presentation/screens")
        for (name in listOf("PlaylistDetailScreen.kt", "AlbumDetailScreen.kt")) {
            val source = screens.resolve(name).readText()
            val call = source.substring(source.indexOf("CollectionDetailLayout(")).substringBefore(") {")
            assertTrue("$name keeps a live backdrop", "liveBackdrop = false" in call)
        }
    }
}
