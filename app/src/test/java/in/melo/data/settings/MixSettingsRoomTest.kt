/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.settings

import `in`.melo.data.preferences.AppSettings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MixSettingsRoomTest {
    private val user = AppSettings(crossfadeSeconds = 6, automixEnabled = true)

    @After fun reset() { MixSettings.setRoomOwnsTiming(false) }

    @Test fun joiningTurnsCrossfadeAndAutoMixOffAndLeavingRestoresTheUsersChoice() {
        MixSettings.applySettings(user)
        assertEquals(6, MixSettings.crossfadeSeconds.value); assertTrue(MixSettings.smartFadeEnabled.value)
        MixSettings.setRoomOwnsTiming(true)
        assertEquals(0, MixSettings.crossfadeSeconds.value); assertFalse(MixSettings.smartFadeEnabled.value)
        MixSettings.setRoomOwnsTiming(false)
        assertEquals(6, MixSettings.crossfadeSeconds.value); assertTrue(MixSettings.smartFadeEnabled.value)
    }

    @Test fun aSettingsChangeInTheRoomIsHeldOffUntilLeaving() {
        MixSettings.applySettings(user)
        MixSettings.setRoomOwnsTiming(true)
        MixSettings.applySettings(user.copy(crossfadeSeconds = 9)) // the user edits settings mid-room
        assertEquals(0, MixSettings.crossfadeSeconds.value); assertFalse(MixSettings.smartFadeEnabled.value)
        MixSettings.setRoomOwnsTiming(false)
        assertEquals(9, MixSettings.crossfadeSeconds.value)
    }

    @Test fun settingsThatAreAlreadyOffStayOffBothWays() {
        MixSettings.applySettings(AppSettings(crossfadeSeconds = 0, automixEnabled = false))
        MixSettings.setRoomOwnsTiming(true); MixSettings.setRoomOwnsTiming(false)
        assertEquals(0, MixSettings.crossfadeSeconds.value); assertFalse(MixSettings.smartFadeEnabled.value)
    }
}
