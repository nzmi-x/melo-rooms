/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.friends

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/** Turns a failed friends call into a short line saying what actually went wrong. */
object FriendsErrors {
    /** The server's explanation from an error body: a JSON message field, or a short plain-text line. */
    fun reasonOf(body: String): String? {
        val text = body.trim()
        if (text.isEmpty() || text.startsWith("<")) return null
        val parsed = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()
        if (parsed != null) {
            for (key in listOf("message", "reason", "detail", "error")) {
                (parsed[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf(String::isNotEmpty)?.let { return it.take(MAX) }
            }
            return null
        }
        return text.lineSequence().first().trim().take(MAX).takeIf(String::isNotEmpty)
    }

    private fun defaultFor(code: Int): String = when {
        code == 400 -> "bad request"
        code == 401 -> "identity missing or not recognised"
        code == 403 -> "not allowed"
        code == 404 -> "not found or expired"
        code == 409 -> "already done"
        code == 429 -> "too many tries, wait a minute"
        code >= 500 -> "server error"
        else -> "request refused"
    }

    fun describe(error: Throwable): String {
        var e: Throwable? = error
        while (e != null) {
            when (e) {
                is FriendsException ->
                    return if (e.code > 0) "HTTP ${e.code}: ${e.reason ?: defaultFor(e.code)}" + (e.path?.let { " ($it)" } ?: "") else e.message.orEmpty()
                is UnknownHostException -> return "network: cannot find the server"
                is SocketTimeoutException -> return "network: the server did not answer in time"
                is ConnectException -> return "network: connection refused"
                is IOException -> return "network: ${e.message ?: "connection problem"}".take(MAX + 9)
            }
            val next = e.cause
            e = if (next === e) null else next
        }
        return (error.message ?: error.javaClass.simpleName).take(MAX)
    }

    private const val MAX = 80
}
