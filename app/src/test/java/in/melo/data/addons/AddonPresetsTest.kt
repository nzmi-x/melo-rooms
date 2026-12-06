/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.addons

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AddonPresetsTest {
    private class FakeSink(initial: List<String> = emptyList()) : AddonPresets.Sink {
        val urls = initial.toMutableList()
        val added = mutableListOf<String>()
        override fun hasUrl(url: String) = urls.any { AddonClient.normalizeBase(it).equals(AddonClient.normalizeBase(url), true) }
        override fun add(url: String, manifest: AddonManifest) { urls += url; added += manifest.id }
        fun removeByUrl(url: String) { urls.removeAll { it == url } }
    }

    private class FakeSeen : AddonPresets.SeenStore {
        val ids = mutableSetOf<String>()
        override fun seen(): Set<String> = ids.toSet()
        override fun markSeen(ids: Set<String>) { this.ids += ids }
    }

    @Test fun presetsAreOrderedOriginFirst() {
        assertEquals(
            listOf("Listen Together Origin", "Monochrome Lossless", "ReZen"),
            AddonPresets.all.map { it.name },
        )
        assertEquals(AddonPresets.ORIGIN_URL, AddonPresets.all[0].baseUrl)
        assertEquals("https://bitchord-monochrome-addon.onrender.com", AddonPresets.all[1].baseUrl)
        assertEquals("https://rezenonance.onrender.com", AddonPresets.all[2].baseUrl)
        assertEquals(AddonPresets.all.size, AddonPresets.all.map { it.id }.toSet().size)
    }

    @Test fun seedsInOrderOnFirstRun() {
        val sink = FakeSink(); val seen = FakeSeen()
        AddonPresets.seed(sink, seen)
        assertEquals(AddonPresets.all.map { it.id }, sink.added)
        assertEquals(AddonPresets.all.map { it.baseUrl }, sink.urls)
    }

    @Test fun seedingIsIdempotent() {
        val sink = FakeSink(); val seen = FakeSeen()
        AddonPresets.seed(sink, seen)
        AddonPresets.seed(sink, seen)
        assertEquals(AddonPresets.all.size, sink.added.size)
    }

    @Test fun deletedPresetIsNotResurrected() {
        val sink = FakeSink(); val seen = FakeSeen()
        AddonPresets.seed(sink, seen)
        sink.removeByUrl("https://rezenonance.onrender.com")
        AddonPresets.seed(sink, seen)
        assertTrue("https://rezenonance.onrender.com" !in sink.urls)
        assertEquals(AddonPresets.all.size, sink.added.size)
    }

    @Test fun existingAddonWithSameUrlIsNotDuplicated() {
        val sink = FakeSink(listOf("https://rezenonance.onrender.com/")); val seen = FakeSeen()
        AddonPresets.seed(sink, seen)
        assertEquals(listOf("listen-together-origin", "monochrome-lossless"), sink.added)
        assertTrue("rezen" in seen.ids)
    }
}
