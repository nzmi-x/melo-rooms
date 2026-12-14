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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The origin preset's startup repair, against a double of the store. */
class AddonPresetsTest {
    private class FakeRegistry(vararg initial: AddonPresets.Installed) : AddonPresets.Registry {
        val list = initial.toMutableList()
        var next = 0
        override fun installed() = list.toList()
        override fun remove(id: String) { list.removeAll { it.id == id } }
        override fun addFirst(url: String, manifest: AddonManifest) { list.add(0, AddonPresets.Installed("new${next++}", url, manifest.name)) }
    }

    private val origin = AddonPresets.Installed("o1", AddonPresets.ORIGIN_URL, AddonPresets.ORIGIN_NAME)
    private val mine = AddonPresets.Installed("u1", "https://my.addon.example", "My addon")
    private val oldToken = AddonPresets.ORIGIN_URL.substringBeforeLast('/') + "/0000"

    @Test fun aMissingOriginIsPutBackFirstWithOneLogLine() {
        val registry = FakeRegistry(mine)
        val logs = mutableListOf<String>()
        assertTrue(AddonPresets.ensureOrigin(registry) { logs += it })
        assertEquals(listOf(AddonPresets.ORIGIN_URL, mine.url), registry.list.map { it.url })
        assertEquals(1, logs.size)
        assertTrue(logs.single().contains("origin"))
    }

    @Test fun anExistingOriginIsLeftAloneWhateverItsSlashOrCase() {
        for (url in listOf(AddonPresets.ORIGIN_URL, AddonPresets.ORIGIN_URL + "/", AddonPresets.ORIGIN_URL + "/manifest.json",
            AddonPresets.ORIGIN_URL.replace("https://origin.tinymong.dev", "HTTPS://Origin.TinyMong.dev"))) {
            val registry = FakeRegistry(AddonPresets.Installed("o", url, "x"))
            assertFalse(url, AddonPresets.ensureOrigin(registry))
            assertEquals(1, registry.list.size)
        }
    }

    @Test fun aDisabledOriginStaysDisabledAndIsNotAddedAgain() {
        val registry = FakeRegistry(origin.copy(enabled = false))
        assertEquals(0, AddonPresets.repair(registry))
        assertEquals(listOf(origin.copy(enabled = false)), registry.list)
    }

    @Test fun anOriginUnderAnotherTokenIsTheSameServiceSoTheCurrentOneReplacesIt() {
        val registry = FakeRegistry(AddonPresets.Installed("old", oldToken, "Origin"), mine)
        assertEquals(1, AddonPresets.repair(registry))
        assertEquals(listOf(AddonPresets.ORIGIN_URL, mine.url), registry.list.map { it.url })
    }

    @Test fun duplicatesKeepTheFirstEnabledExactOrigin() {
        val entries = listOf(
            origin.copy(id = "a", enabled = false),
            AddonPresets.Installed("b", oldToken, "Origin"),
            origin.copy(id = "c", url = AddonPresets.ORIGIN_URL + "/"),
            origin.copy(id = "d"),
        )
        assertEquals(setOf("a", "b", "d"), AddonPresets.duplicates(entries))
    }

    @Test fun anyOtherAddonListedTwiceIsListedOnce() {
        val entries = listOf(origin, mine.copy(id = "x", enabled = false), mine.copy(id = "y", url = mine.url + "/"), mine.copy(id = "z"))
        assertEquals(setOf("x", "z"), AddonPresets.duplicates(entries))
    }

    @Test fun repairIsIdempotent() {
        val registry = FakeRegistry(mine, origin, origin.copy(id = "o2"))
        AddonPresets.repair(registry)
        val after = registry.list.toList()
        assertEquals(0, AddonPresets.repair(registry))
        assertEquals(after, registry.list)
        assertEquals(1, registry.list.count(AddonPresets::isOrigin))
    }

    @Test fun anotherHostIsNeverTakenForTheOrigin() {
        assertFalse(AddonPresets.isOrigin(AddonPresets.Installed("x", "https://other.example/addon/86f1", AddonPresets.ORIGIN_NAME)))
        assertFalse(AddonPresets.isOrigin(AddonPresets.Installed("x", "https://origin.tinymong.dev/other/86f1", "x")))
        assertTrue(AddonPresets.isOrigin(AddonConfig(id = "o", url = AddonPresets.ORIGIN_URL, name = "anything")))
    }

    @Test fun theSeededManifestAnswersSearchAndStream() {
        val manifest = AddonPresets.originManifest
        assertTrue(manifest.declares("search") && manifest.declares("stream"))
        assertTrue(manifest.isPlayable)
        assertTrue(manifest.downloadsAllowed)
    }
}
