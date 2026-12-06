/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.rooms

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Where the session service lives. Placeholder: naz sets the real host before shipping. */
object RoomEndpoint {
    const val HTTP_BASE = "https://listen.tinymong.dev"

    /** The websocket base for an HTTP base (`https` becomes `wss`). */
    fun wsBase(httpBase: String = HTTP_BASE): String = when {
        httpBase.startsWith("https://") -> "wss://" + httpBase.removePrefix("https://")
        httpBase.startsWith("http://") -> "ws://" + httpBase.removePrefix("http://")
        else -> httpBase
    }

    /** The room code in a `POST /rooms` answer; accepts `code`, `room` or `id`. */
    fun parseCreated(body: String): String? = runCatching {
        val obj: JsonObject = Json.parseToJsonElement(body).jsonObject
        listOf("code", "room", "id").firstNotNullOfOrNull { obj[it]?.jsonPrimitive?.contentOrNull?.takeIf(String::isNotBlank) }
    }.getOrNull()

    /** Creates a room; a failure is a value, never an exception. */
    suspend fun create(httpBase: String = HTTP_BASE, http: HttpClient = HttpClient(OkHttp)): Result<String> = runCatching {
        val body = http.post("${httpBase.trimEnd('/')}/rooms").bodyAsText()
        parseCreated(body) ?: error("no room code in the answer")
    }.onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
}
