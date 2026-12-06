/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.downloads

import `in`.melo.data.addons.AddonClient
import `in`.melo.data.addons.AddonConfig
import `in`.melo.data.addons.AddonPresets
import `in`.melo.data.addons.AddonStream
import `in`.melo.data.addons.ResolvedStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DownloadWiringTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun addon(id: String, url: String) = AddonConfig(id = id, url = url, name = id)
    private val origin = addon("origin", AddonPresets.ORIGIN_URL)
    private val mono = addon("mono", "https://bitchord-monochrome-addon.onrender.com")
    private val policy = LosslessDownloadPolicy()

    @Test fun originIsAskedFirstAndWinsWhenItHasTheTrack() = runBlocking {
        val asked = mutableListOf<String>()
        val picked = policy.pickSource(listOf(mono, origin)) { asked += it.id; "file-from-${it.id}" }
        assertEquals(listOf("origin"), asked)
        assertEquals("origin", picked?.addon?.id)
    }

    @Test fun fallsBackToTheNextAddonOnlyWhenTheOriginHasNothing() = runBlocking {
        val asked = mutableListOf<String>()
        val picked = policy.pickSource(listOf(origin, mono)) { asked += it.id; if (it.id == "mono") "m" else null }
        assertEquals(listOf("origin", "mono"), asked)
        assertEquals("m", picked?.result)
        assertNull(policy.pickSource(listOf(origin, mono)) { null as String? })
    }

    private fun resolved(json: String) = ResolvedStream(
        "origin", "Origin", "qobuz:1", AddonClient.JSON.decodeFromString(AddonStream.serializer(), json), 200,
    )

    @Test fun qualityIsReadFromTheStreamAndDrivesTheFlag() {
        val flac = qualityOf(resolved("""{"url":"https://o/x.flac","codec":"flac","bitDepth":24,"sampleRate":96000}"""))
        assertEquals(DownloadedQuality("flac", 24, 96_000), flac)
        assertFalse(policy.isUpgradeable(flac))
        val aac = qualityOf(resolved("""{"url":"https://o/x.m4a","codec":"aac","bitrate":256000}"""))
        assertTrue(policy.isUpgradeable(aac))
        val bare = qualityOf(resolved("""{"url":"https://o/x.flac?sig=1"}"""))
        assertEquals("flac", bare.format)
        assertTrue(policy.isUpgradeable(bare)) // no depth or rate stated
    }

    @Test fun qualityStorePersistsAndFiltersUpgradeable() {
        val file = tmp.newFile("q.json")
        file.delete()
        val store = DownloadQualityStore(file)
        store.put("a", DownloadQualityRecord(addonId = "origin", addonKey = "qobuz:1", upgradeable = true))
        store.put("b", DownloadQualityRecord(addonId = "origin", addonKey = "qobuz:2", format = "flac", bitDepth = 24, sampleRateHz = 96_000, upgradeable = false))
        val reopened = DownloadQualityStore(file)
        assertEquals(setOf("a", "b"), reopened.all().keys)
        assertEquals(setOf("a"), reopened.upgradeable().keys)
        reopened.remove("a")
        assertTrue(DownloadQualityStore(file).get("a") == null)
    }

    @Test fun upgradeAnswersParseFromObjectsAndText() {
        assertEquals(
            UpgradeResult(true, DownloadedQuality("flac", 24, 88_200)),
            UpgradeResult.parse("""{"upgraded":true,"from":"16/44.1","to":"24/88.2"}"""),
        )
        assertEquals(
            UpgradeResult(true, DownloadedQuality("flac", 24, 96_000)),
            UpgradeResult.parse("""{"upgraded":true,"to":{"bitDepth":24,"sampleRate":96000}}"""),
        )
        assertEquals(false, UpgradeResult.parse("""{"upgraded":false}""")?.upgraded)
        assertNull(UpgradeResult.parse("garbage"))
    }

    // ---- refresh loop against a fake origin ----

    private class FakeOrigin(val answers: Map<String, UpgradeResult>, val failing: Set<String> = emptySet()) : UpgradeOrigin {
        val asked = mutableListOf<String>()
        override suspend fun upgrade(key: String): UpgradeResult {
            asked += key
            if (key in failing) error("boom")
            return answers.getValue(key)
        }
    }

    private class FakeReplacer(val ok: Boolean = true) : FileReplacer {
        val replaced = mutableListOf<String>()
        override suspend fun replace(trackId: String, record: DownloadQualityRecord, to: DownloadedQuality): Boolean {
            if (ok) replaced += trackId
            return ok
        }
    }

    private fun lossyRecord(key: String?, addon: String? = "origin") =
        DownloadQualityRecord(addonId = addon, addonKey = key, cacheKey = "addonfile:$addon:$key", format = "flac", bitDepth = 16, sampleRateHz = 44_100, upgradeable = true)

    private val hiRes = UpgradeResult(true, DownloadedQuality("flac", 24, 88_200))
    private val big = 10L * 1024 * 1024 * 1024

    private fun newStore(name: String) = DownloadQualityStore(tmp.newFile(name).also { it.delete() })

    @Test fun refreshUpgradesStoresNewQualityAndReports() = runBlocking {
        val store = newStore("r.json")
        store.put("t1", lossyRecord("qobuz:1"))
        store.put("t2", lossyRecord("qobuz:2"))
        store.put("t3", lossyRecord("qobuz:3", addon = "mono")) // not an origin file
        store.put("t4", lossyRecord(null, addon = null)) // YouTube file
        val origin = FakeOrigin(mapOf("qobuz:1" to hiRes, "qobuz:2" to UpgradeResult(false, null)))
        val replacer = FakeReplacer()
        val report = LosslessRefresher(store, origin, replacer, { "origin" }, { big }).run()
        assertEquals(RefreshReport(upgraded = 1, stillLossy = 3, failed = 0), report)
        assertEquals(listOf("qobuz:1", "qobuz:2"), origin.asked)
        assertEquals(listOf("t1"), replacer.replaced)
        val t1 = store.get("t1")!!
        assertEquals(24, t1.bitDepth); assertEquals(88_200, t1.sampleRateHz); assertFalse(t1.upgradeable)
        assertTrue(store.get("t2")!!.upgradeable)
    }

    @Test fun refreshSkipsWhenFreeSpaceIsUnderTwoGiB() = runBlocking {
        val store = newStore("s.json")
        store.put("t1", lossyRecord("qobuz:1"))
        val origin = FakeOrigin(mapOf("qobuz:1" to hiRes))
        val report = LosslessRefresher(store, origin, FakeReplacer(), { "origin" }, { LosslessRefresher.MIN_FREE_BYTES - 1 }).run()
        assertTrue(report.lowSpace)
        assertTrue(origin.asked.isEmpty())
    }

    @Test fun failedReplaceOrOriginErrorLeavesTheEntryFlagged() = runBlocking {
        val store = newStore("f.json")
        store.put("t1", lossyRecord("qobuz:1"))
        store.put("t2", lossyRecord("qobuz:2"))
        val origin = FakeOrigin(mapOf("qobuz:1" to hiRes), failing = setOf("qobuz:2"))
        val report = LosslessRefresher(store, origin, FakeReplacer(ok = false), { "origin" }, { big }).run()
        assertEquals(RefreshReport(upgraded = 0, stillLossy = 2, failed = 1), report)
        assertEquals(setOf("t1", "t2"), store.upgradeable().keys)
    }
}
