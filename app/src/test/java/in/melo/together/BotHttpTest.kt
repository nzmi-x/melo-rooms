/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.together

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The bot's control API as the app calls it: request building and error mapping, no network. */
class BotHttpTest {
    private val base = "http://10.0.0.5:8790"
    private val token = "tok-123"

    private fun parse(body: String): JsonObject = Json.parseToJsonElement(body).jsonObject

    @Test fun everyRequestCarriesTheTokenHeaderAndItsPath() {
        for ((path, body) in listOf("start" to botStartBody("ab1234"), "stop" to botStopBody(),
            "volume" to botVolumeBody(40), "mute" to botMuteBody(true))) {
            val request = botRequest(base, token, path, body)!!
            assertEquals("$base/$path", request.url)
            assertEquals(mapOf("X-Bot-Token" to token), request.headers)
            assertEquals(body.toString(), request.body)
        }
    }

    @Test fun tokenNeverGoesIntoTheUrl() {
        val request = botRequest(base, token, "start", botStartBody("ABC234"))!!
        assertFalse(token in request.url)
        assertFalse(token in request.body)
    }

    @Test fun baseUrlSlashesAreNormalised() {
        assertEquals("$base/stop", botRequest("$base/", token, "stop", botStopBody())!!.url)
        assertEquals("$base/stop", botRequest("  $base//  ", token, "/stop", botStopBody())!!.url)
        assertEquals("https://bot.example/ctl/mute", botRequest("https://bot.example/ctl", token, "mute", botMuteBody(false))!!.url)
    }

    @Test fun blankAddressOrTokenBuildsNothing() {
        assertNull(botRequest("", token, "start", botStartBody("ABC234")))
        assertNull(botRequest("   ", token, "start", botStartBody("ABC234")))
        assertNull(botRequest(base, "", "start", botStartBody("ABC234")))
        assertNull(botRequest(base, "  ", "stop", botStopBody()))
        assertFalse(botConfigured("", token))
        assertFalse(botConfigured(base, ""))
        assertTrue(botConfigured(base, token))
    }

    @Test fun startSendsTheCodeUppercased() {
        assertEquals("""{"code":"ABC234"}""", botStartBody(" abc234 ").toString())
        assertEquals("ABC234", botStartBody("AbC234").getValue("code").jsonPrimitive.content)
    }

    @Test fun stopSendsAnEmptyObject() {
        assertEquals("{}", botStopBody().toString())
    }

    @Test fun volumeIsAnIntegerHeldToZeroThroughAHundred() {
        assertEquals("""{"percent":40}""", botVolumeBody(40).toString())
        assertFalse(botVolumeBody(40).getValue("percent").jsonPrimitive.isString)
        for ((given, sent) in listOf(-5 to 0, Int.MIN_VALUE to 0, 0 to 0, 100 to 100, 101 to 100, Int.MAX_VALUE to 100)) {
            assertEquals(sent, parse(botRequest(base, token, "volume", botVolumeBody(given))!!.body).getValue("percent").jsonPrimitive.int)
        }
    }

    @Test fun muteIsAJsonBoolean() {
        for (muted in listOf(true, false)) {
            val value = botMuteBody(muted).getValue("muted").jsonPrimitive
            assertFalse(value.isString)
            assertEquals(muted, value.boolean)
        }
        assertEquals("""{"muted":true}""", botMuteBody(true).toString())
    }

    @Test fun successIsNotAFailure() {
        for (status in listOf(200, 201, 204, 299)) assertNull(botFailure(status, """{"ok":true}"""))
    }

    @Test fun non2xxMapsToAFailureWithTheApiError() {
        val unauthorized = botFailure(401, """{"error":"unauthorized"}""")!!
        assertEquals("bot_unauthorized", unauthorized.code)
        assertEquals(401, unauthorized.status)
        assertEquals("The bot said 401: unauthorized.", unauthorized.message)

        val invalid = botFailure(422, """{"error":"code must be a party code"}""")!!
        assertEquals("bot_http_422", invalid.code)
        assertEquals("The bot said 422: code must be a party code.", invalid.message)

        for (status in listOf(199, 300, 404, 500, 502)) assertNotNull("status $status", botFailure(status, ""))
    }

    @Test fun unreadableErrorBodiesStillFail() {
        for (body in listOf("", "<html>bad gateway</html>", "[1]", """{"error":""}""", """{"other":1}""")) {
            val failure = botFailure(502, body)!!
            assertEquals("bot_http_502", failure.code)
            assertEquals("The bot said 502.", failure.message)
        }
    }

    @Test fun aLongApiErrorIsCut() {
        val failure = botFailure(422, """{"error":"${"x".repeat(1000)}"}""")!!
        assertTrue(failure.message!!.length < 260)
    }
}
