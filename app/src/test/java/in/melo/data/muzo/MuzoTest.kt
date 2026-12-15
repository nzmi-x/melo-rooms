/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.muzo

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MuzoTest {
    @Test fun keysAreReadLikeTheAddonPageReadsThem() {
        assertTrue(Muzo.isValidKey("muzo_live_abcdEFGH1234"))
        assertTrue(Muzo.isValidKey("  muzo_live_abcdEFGH1234 \n"))
        assertFalse(Muzo.isValidKey("muzo_short"))
        assertFalse(Muzo.isValidKey("live_abcdEFGH1234"))
        assertFalse(Muzo.isValidKey("muzo_live_abc/../x1234"))
        assertFalse(Muzo.isValidKey("muzo_live_abc?q=1234"))
    }

    @Test fun theAddonAddressCarriesTheKeyAsItsFirstSegment() {
        assertEquals("https://melo-addon.kouzu.in/muzo_live_abcdEFGH1234", Muzo.addonUrl(" muzo_live_abcdEFGH1234 "))
    }

    @Test fun noKeyMeansNoAddon() {
        assertFalse(MuzoSettings(enabled = true).active)
        assertFalse(MuzoSettings(apiKey = "muzo_live_abcdEFGH1234", enabled = false).active)
        assertTrue(MuzoSettings(apiKey = "muzo_live_abcdEFGH1234", enabled = true).active)
        assertNull(Muzo.config())
    }

    @Test fun quotaExhaustedIsPerDay() {
        val exhausted = MuzoSettings(apiKey = "muzo_live_abcdEFGH1234", enabled = true, quotaExhaustedOn = "2026-12-15")
        assertTrue(Muzo.isQuotaExhaustedToday(exhausted, "2026-12-15"))
        assertFalse(Muzo.isQuotaExhaustedToday(exhausted, "2026-12-16"))
        assertFalse(Muzo.isQuotaExhaustedToday(MuzoSettings(), "2026-12-15"))
    }
}
