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

/** Startup against one store that both lists and receives the seeded add-on, as the real one does. */
class OriginStartupTest {
    private val origin = AddonPresets.ORIGIN_URL
    private val oldToken = "https://origin.tinymong.dev/addon/00000000000000000000000000000000000000000000dead"
    private val oldToken2 = "https://origin.tinymong.dev/addon/11111111111111111111111111111111111111111111beef"
    private val name = "Listen Together Origin"

    private class Store(initial: List<AddonPresets.Installed> = emptyList()) : AddonPresets.Registry, AddonPresets.Sink {
        val list = initial.toMutableList()
        var loaded = true
        private var n = 0
        override fun installed() = list.toList()
        override fun remove(id: String) { list.removeAll { it.id == id } }
        override fun hasUrl(url: String) = list.any { AddonUrls.same(it.url, url) }
        override fun add(url: String, manifest: AddonManifest) { list += AddonPresets.Installed("new${n++}", url, manifest.displayName) }
        override fun addFirst(url: String, manifest: AddonManifest) { list.add(0, AddonPresets.Installed("new${n++}", url, manifest.displayName)) }
    }

    private class Seen : AddonPresets.SeenStore {
        val ids = mutableSetOf<String>()
        override fun seen() = ids.toSet()
        override fun markSeen(ids: Set<String>) { this.ids += ids }
    }

    private class Flag : AddonPresets.DoneFlag { override var done = false }

    private fun entry(id: String, url: String, enabled: Boolean = true, name: String = this.name) = AddonPresets.Installed(id, url, name, enabled)
    private fun Store.startup(seen: Seen = Seen(), flag: Flag = Flag()) = AddonPresets.startup({ loaded }, this, this, seen, flag)
    private fun Store.origins() = list.filter { AddonUrls.sameService(it.url, origin) }

    @Test fun twoEntriesWithTheSameUrlCollapseToOne() {
        val s = Store(listOf(entry("a", origin), entry("b", origin)))
        s.startup()
        assertEquals(listOf("a"), s.origins().map { it.id })
    }

    @Test fun anOlderTokenCopyIsTheSameAddonAndTheCurrentUrlIsKept() {
        val s = Store(listOf(entry("old", oldToken), entry("cur", origin)))
        s.startup()
        assertEquals(listOf("cur"), s.list.map { it.id })
        assertEquals(origin, s.list.single().url)
    }

    @Test fun theCurrentUrlIsKeptEvenWhenTheOlderOneComesFirst() {
        val s = Store(listOf(entry("old", oldToken), entry("old2", oldToken2), entry("cur", origin)))
        s.startup()
        assertEquals(listOf("cur"), s.list.map { it.id })
    }

    @Test fun onlyOlderTokensLeftOneCurrentOriginAfterStartup() {
        val s = Store(listOf(entry("old", oldToken), entry("old2", oldToken2)))
        s.startup()
        assertEquals(1, s.origins().size)
        assertEquals(origin, s.origins().single().url)
    }

    @Test fun withNoExactEntryTheFirstEnabledOneWouldStayAmongOlderTokens() {
        val dup = AddonPresets.duplicates(listOf(entry("a", oldToken, enabled = false), entry("b", oldToken2, enabled = true), entry("c", oldToken, enabled = true)))
        assertEquals(setOf("a", "c"), dup)
    }

    @Test fun anEntryRenamedByItsManifestIsStillTheOriginByItsAddress() {
        val s = Store(listOf(entry("cur", origin, name = "Origin"), entry("old", oldToken, name = "Something else")))
        s.startup()
        assertEquals(listOf("cur"), s.list.map { it.id })
    }

    @Test fun startupBeforeTheStoreHasLoadedDoesNothingAndAfterwardsLeavesOne() {
        val s = Store(listOf(entry("a", origin)))
        s.loaded = false
        s.list.clear() // what an unread store looks like
        assertFalse(s.startup())
        assertTrue("nothing was added on top of an unread list", s.list.isEmpty())
        // the saved copies arrive, then the load triggers startup
        s.list += listOf(entry("a", origin), entry("b", oldToken))
        s.loaded = true
        assertTrue(s.startup())
        assertEquals(listOf("a"), s.list.map { it.id })
    }

    @Test fun runningStartupAgainAndAgainChangesNothing() {
        val s = Store(listOf(entry("a", origin), entry("b", oldToken), AddonPresets.Installed("u", "https://mine.example/x", "Mine")))
        val seen = Seen(); val flag = Flag()
        s.startup(seen, flag)
        val after = s.list.map { it.id }
        repeat(3) { s.startup(seen, flag) }
        assertEquals(after, s.list.map { it.id })
        assertEquals(1, s.origins().size)
        // and from empty
        val fresh = Store(); val seen2 = Seen(); val flag2 = Flag()
        fresh.startup(seen2, flag2); fresh.startup(seen2, flag2)
        assertEquals(1, fresh.list.size)
    }

    @Test fun aUserAddedAddonIsNeverRemoved() {
        val mine = AddonPresets.Installed("u1", "https://mine.example/addon/abc", "Mine")
        val sameHostOtherPath = AddonPresets.Installed("u2", "https://origin.tinymong.dev/other/thing", "Other thing")
        val s = Store(listOf(entry("a", origin), entry("b", oldToken), mine, sameHostOtherPath))
        repeat(2) { s.startup() }
        assertTrue(s.list.any { it.id == "u1" } && s.list.any { it.id == "u2" })
        assertEquals(3, s.list.size)
    }

    @Test fun serviceIdentityIsHostAndAddonPathNotTheToken() {
        assertTrue(AddonUrls.sameService(origin, oldToken))
        assertTrue(AddonUrls.sameService(origin + "/", oldToken.replace("https", "HTTPS")))
        assertFalse(AddonUrls.sameService(origin, "https://other.example/addon/abc"))
        assertFalse(AddonUrls.sameService(origin, "http://origin.tinymong.dev/addon/abc"))
        assertFalse(AddonUrls.sameService(origin, "https://origin.tinymong.dev/other/abc"))
        assertFalse(AddonUrls.sameService("https://origin.tinymong.dev", origin))
    }
}
