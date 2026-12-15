/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.together

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BotFrameTest {
    private fun JsonObject.str(key: String): JsonPrimitive = getValue(key).jsonPrimitive

    private fun assertBot(frame: JsonObject, botAction: String, vararg extra: String) {
        assertEquals(setOf("type", "action", "botAction", *extra), frame.keys)
        listOf("type" to "control", "action" to "bot", "botAction" to botAction).forEach { (key, value) ->
            assertTrue("$key is a string", frame.str(key).isString)
            assertEquals(value, frame.str(key).content)
        }
    }

    @Test fun startCarriesOnlyTheAction() {
        assertBot(botStartFrame(), "start")
        assertEquals("""{"type":"control","action":"bot","botAction":"start"}""", botStartFrame().toString())
    }

    @Test fun stopCarriesOnlyTheAction() {
        assertBot(botStopFrame(), "stop")
        assertEquals("""{"type":"control","action":"bot","botAction":"stop"}""", botStopFrame().toString())
    }

    @Test fun volumeCarriesAnIntegerPercent() {
        val frame = botVolumeFrame(40)
        assertBot(frame, "volume", "percent")
        assertFalse("percent is a number", frame.str("percent").isString)
        assertEquals(40, frame.str("percent").int)
        assertEquals("""{"type":"control","action":"bot","botAction":"volume","percent":40}""", frame.toString())
    }

    @Test fun volumeIsHeldToZeroThroughAHundred() {
        assertEquals(0, botVolumeFrame(-5).str("percent").int)
        assertEquals(0, botVolumeFrame(Int.MIN_VALUE).str("percent").int)
        assertEquals(0, botVolumeFrame(0).str("percent").int)
        assertEquals(100, botVolumeFrame(100).str("percent").int)
        assertEquals(100, botVolumeFrame(101).str("percent").int)
        assertEquals(100, botVolumeFrame(Int.MAX_VALUE).str("percent").int)
    }

    @Test fun muteCarriesABoolean() {
        for (muted in listOf(true, false)) {
            val frame = botMuteFrame(muted)
            assertBot(frame, "mute", "muted")
            assertFalse("muted is a JSON boolean, not a string", frame.str("muted").isString)
            assertEquals(muted, frame.str("muted").boolean)
        }
        assertEquals("""{"type":"control","action":"bot","botAction":"mute","muted":true}""", botMuteFrame(true).toString())
    }

    @Test fun otherControlFramesKeepTheirShape() {
        assertEquals("""{"type":"control","action":"kick","memberId":"m1"}""",
            controlFrame("kick") { put("memberId", JsonPrimitive("m1")) }.toString())
        assertEquals("""{"type":"control","action":"end"}""", controlFrame("end").toString())
    }
}
