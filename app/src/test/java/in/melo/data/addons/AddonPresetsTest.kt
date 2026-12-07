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

class AddonPresetsTest {
    private class FakeSink(initial: List<String> = emptyList()) : AddonPresets.Sink {
        val urls = initial.toMutableList()
        val added = mutableListOf<String>()
        override fun hasUrl(url: String) = urls.any { AddonUrls.same(it, url) }
        override fun add(url: String, manifest: AddonManifest) { urls += url; added += manifest.id }
        override fun addFirst(url: String, manifest: AddonManifest) { urls.add(0, url); added += manifest.id }
        fun removeByUrl(url: String) { urls.removeAll { it == url } }
    }

    private class FakeSeen : AddonPresets.SeenStore {
        val ids = mutableSetOf<String>()
        override fun seen(): Set<String> = ids.toSet()
        override fun markSeen(ids: Set<String>) { this.ids += ids }
    }

    private val monochrome = AddonPresets.retired[0]
    private val rezen = AddonPresets.retired[1]

    private class FakeRegistry(vararg initial: AddonPresets.Installed) : AddonPresets.Registry {
        val list = initial.toMutableList()
        override fun installed() = list.toList()
        override fun remove(id: String) { list.removeAll { it.id == id } }
    }

    private class FakeFlag : AddonPresets.DoneFlag { override var done = false }

    private fun installed(id: String, p: AddonPresets.Preset) = AddonPresets.Installed(id, p.baseUrl, p.name)
    private val origin = AddonPresets.Installed("o1", AddonPresets.ORIGIN_URL, "Listen Together Origin")
    private val mine = AddonPresets.Installed("u1", "https://my.addon.example", "My addon")

    @Test fun aFreshInstallSeedsExactlyTheOrigin() {
        val sink = FakeSink(); val seen = FakeSeen()
        AddonPresets.seed(sink, seen)
        assertEquals(listOf("listen-together-origin"), sink.added)
        assertEquals(listOf(AddonPresets.ORIGIN_URL), sink.urls)
        assertEquals(1, AddonPresets.all.size)
        assertTrue(AddonPresets.all.none { it.name == "Monochrome Lossless" || it.name == "ReZen" })
    }

    @Test fun seedingIsIdempotentAndADeletedOriginIsNotResurrected() {
        val sink = FakeSink(); val seen = FakeSeen()
        AddonPresets.seed(sink, seen)
        AddonPresets.seed(sink, seen)
        assertEquals(1, sink.added.size)
        sink.removeByUrl(AddonPresets.ORIGIN_URL)
        AddonPresets.seed(sink, seen)
        assertEquals(1, sink.added.size)
    }

    @Test fun anExistingOriginWithTheSameUrlIsNotDuplicated() {
        val sink = FakeSink(listOf(AddonPresets.ORIGIN_URL + "/")); val seen = FakeSeen()
        AddonPresets.seed(sink, seen)
        assertTrue(sink.added.isEmpty())
        assertTrue("listen-together-origin" in seen.ids)
    }

    @Test fun migrationRemovesTheSeededStockAndKeepsTheOriginAndAUserAddedOne() {
        val registry = FakeRegistry(origin, installed("m1", monochrome), installed("r1", rezen), mine)
        val seen = FakeSeen().also { it.ids += listOf("listen-together-origin", "monochrome-lossless", "rezen") }
        val removed = AddonPresets.retireStock(registry, seen, FakeFlag())
        assertEquals(2, removed)
        assertEquals(listOf("o1", "u1"), registry.list.map { it.id })
    }

    @Test fun aUserAddedAddonKeptUnderItsOwnNameSurvivesEvenAtAStockAddress() {
        // Same address as a stock preset, but a name the seeding never gave it: the listener's own entry.
        val theirs = AddonPresets.Installed("u2", rezen.baseUrl, "My ReZen")
        val registry = FakeRegistry(origin, theirs)
        val seen = FakeSeen().also { it.ids += listOf("rezen") }
        assertEquals(0, AddonPresets.retireStock(registry, seen, FakeFlag()))
        assertEquals(2, registry.list.size)
    }

    @Test fun migrationRunsOnceAndIsIdempotent() {
        val registry = FakeRegistry(origin, installed("m1", monochrome))
        val seen = FakeSeen().also { it.ids += "monochrome-lossless" }
        val flag = FakeFlag()
        assertEquals(1, AddonPresets.retireStock(registry, seen, flag))
        assertTrue(flag.done)
        // The listener adds it back on purpose afterwards: a second run leaves it.
        registry.list += installed("m2", monochrome)
        assertEquals(0, AddonPresets.retireStock(registry, seen, flag))
        assertEquals(listOf("o1", "m2"), registry.list.map { it.id })
    }

    @Test fun withNoMarkerNothingIsGuessedAndNothingIsRemoved() {
        val registry = FakeRegistry(origin, installed("m1", monochrome), installed("r1", rezen), mine)
        val flag = FakeFlag()
        assertEquals(0, AddonPresets.retireStock(registry, FakeSeen(), flag))
        assertEquals(4, registry.list.size)
    }

    @Test fun theOriginIsNeverRemovedEvenIfSomethingClaimsItsId() {
        val registry = FakeRegistry(origin)
        val seen = FakeSeen().also { it.ids += listOf("listen-together-origin", "monochrome-lossless", "rezen") }
        assertEquals(0, AddonPresets.retireStock(registry, seen, FakeFlag()))
        assertEquals(listOf("o1"), registry.list.map { it.id })
    }

    @Test fun withTheOriginAsTheOnlyAddonItIsWhatSearchAndResolveAsk() {
        val config = AddonConfig(id = "o1", url = AddonPresets.ORIGIN_URL, name = "Listen Together Origin")
        val policy = `in`.melo.data.downloads.LosslessDownloadPolicy()
        assertEquals(listOf(config), policy.order(listOf(config)))
        assertEquals(config, policy.next(listOf(config), emptySet()))
        assertEquals(null, policy.next(listOf(config), setOf("o1")))
        assertTrue(policy.isOrigin(config))
    }

    @Test fun startupRestoresAMissingOriginAsTheFirstAddon() {
        val sink = FakeSink(listOf("https://my.addon.example"))
        val logs = mutableListOf<String>()
        assertTrue(AddonPresets.ensureOrigin(sink) { logs += it })
        assertEquals(listOf(AddonPresets.ORIGIN_URL, "https://my.addon.example"), sink.urls)
        assertEquals(1, logs.size)
        assertTrue(logs.single().contains("origin"))
    }

    @Test fun startupRestoresTheOriginEvenWhenItWasOfferedBefore() {
        // The seeding marker says it was offered, and it is gone: seeding alone never brings it back, the repair does.
        val sink = FakeSink(); val seen = FakeSeen().also { it.ids += "listen-together-origin" }
        AddonPresets.seed(sink, seen)
        assertTrue(sink.urls.isEmpty())
        assertTrue(AddonPresets.ensureOrigin(sink))
        assertEquals(listOf(AddonPresets.ORIGIN_URL), sink.urls)
    }

    @Test fun startupLeavesAnExistingOriginAloneAndIsIdempotent() {
        val sink = FakeSink(listOf(AddonPresets.ORIGIN_URL + "/"))
        val logs = mutableListOf<String>()
        assertFalse(AddonPresets.ensureOrigin(sink) { logs += it })
        assertFalse(AddonPresets.ensureOrigin(sink) { logs += it })
        assertEquals(listOf(AddonPresets.ORIGIN_URL + "/"), sink.urls)
        assertTrue(logs.isEmpty() && sink.added.isEmpty())
        val fresh = FakeSink()
        assertTrue(AddonPresets.ensureOrigin(fresh)); assertFalse(AddonPresets.ensureOrigin(fresh))
        assertEquals(1, fresh.added.size)
    }

    @Test fun anOriginWithAnotherTokenIsAnotherAddonSoTheRealOneIsInstalled() {
        val sink = FakeSink(listOf(AddonPresets.ORIGIN_URL.substringBeforeLast('/') + "/0000"))
        assertTrue(AddonPresets.ensureOrigin(sink))
        assertEquals(AddonPresets.ORIGIN_URL, sink.urls.first())
        assertEquals(2, sink.urls.size)
    }

    @Test fun retireStockNeverRemovesTheOriginEvenWhenItsNameMatchesARetiredPreset() {
        val renamed = AddonPresets.Installed("o1", AddonPresets.ORIGIN_URL, "ReZen")
        val registry = FakeRegistry(renamed)
        val seen = FakeSeen().also { it.ids += listOf("rezen", "monochrome-lossless", "listen-together-origin") }
        assertEquals(0, AddonPresets.retireStock(registry, seen, FakeFlag()))
        assertEquals(listOf(renamed), registry.list)
    }

    @Test fun aRegistryOfOnlyTheOriginSurvivesMigrationUntouched() {
        val registry = FakeRegistry(origin)
        val seen = FakeSeen().also { it.ids += listOf("monochrome-lossless", "rezen") }
        assertEquals(0, AddonPresets.retireStock(registry, seen, FakeFlag()))
        assertEquals(listOf(origin), registry.list)
    }

    // ── duplicates ───────────────────────────────────────────────────────────

    private fun entry(id: String, url: String, name: String = "Listen Together Origin", enabled: Boolean = true) = AddonPresets.Installed(id, url, name, enabled)

    @Test fun anOriginInAnotherSpellingIsNotAddedAgain() {
        for (spelling in listOf(
            AddonPresets.ORIGIN_URL + "/",
            AddonPresets.ORIGIN_URL.replace("https://origin", "HTTPS://ORIGIN") + "/manifest.json",
            AddonPresets.ORIGIN_URL + "?v=2#top",
            "  " + AddonPresets.ORIGIN_URL + "  ",
        )) {
            val sink = FakeSink(listOf(spelling))
            assertFalse(spelling, AddonPresets.ensureOrigin(sink))
            assertTrue(sink.added.isEmpty())
        }
    }

    @Test fun twoOriginEntriesCollapseToTheFirstEnabledExactOne() {
        val entries = listOf(
            entry("a", AddonPresets.ORIGIN_URL.substringBeforeLast('/') + "/oldtoken", enabled = true), // an older build's address
            entry("b", AddonPresets.ORIGIN_URL + "/", enabled = false),
            entry("c", AddonPresets.ORIGIN_URL, enabled = true),
            entry("d", AddonPresets.ORIGIN_URL, enabled = true),
            AddonPresets.Installed("u", "https://my.addon.example", "Mine"),
        )
        assertEquals(setOf("a", "b", "d"), AddonPresets.duplicates(entries))
    }

    @Test fun startupDeletesTheExtrasAndKeepsTheOneAndOtherAddons() {
        val registry = FakeRegistry(entry("a", AddonPresets.ORIGIN_URL), entry("b", AddonPresets.ORIGIN_URL + "/"), mine)
        assertEquals(1, AddonPresets.dedupe(registry))
        assertEquals(listOf("a", "u1"), registry.list.map { it.id })
        assertEquals(0, AddonPresets.dedupe(registry)) // idempotent
    }

    @Test fun readingTheStoreCollapsesCopiesOfAnyAddonToTheFirstEnabled() {
        val entries = listOf(
            entry("x", "https://my.addon.example/", "Mine", enabled = false),
            entry("y", "https://MY.addon.example", "Mine", enabled = true),
            entry("z", "https://my.addon.example/other", "Other"),
        )
        assertEquals(setOf("x"), AddonPresets.duplicates(entries))
    }

    @Test fun aSingleOriginEntryAndANoOpListAreLeftAlone() {
        assertTrue(AddonPresets.duplicates(listOf(entry("a", AddonPresets.ORIGIN_URL))).isEmpty())
        assertTrue(AddonPresets.duplicates(emptyList()).isEmpty())
    }

    @Test fun addressKeysKeepThePathExactlyAndIgnoreTheRest() {
        assertEquals("https://h.example/addon/AbC", AddonUrls.key(" HTTPS://H.Example/addon/AbC/?q=1#f "))
        assertFalse(AddonUrls.same("https://h.example/addon/AbC", "https://h.example/addon/abc")) // the token is case-sensitive
        assertTrue(AddonUrls.same("https://h.example/a/manifest.json", "https://h.example/a"))
    }
}
