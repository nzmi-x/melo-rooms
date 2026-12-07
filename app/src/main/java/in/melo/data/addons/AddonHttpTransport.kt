/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.addons

import `in`.melo.BuildConfig
import `in`.melo.data.friends.FriendsTransport
import `in`.melo.data.friends.HttpReply
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** One call made the way add-on calls are: the add-on client's OkHttp, its Accept and User-Agent, nothing else added. */
class AddonHttpTransport : FriendsTransport {
    override suspend fun send(method: String, url: String, headers: Map<String, String>, body: String?): HttpReply =
        withContext(Dispatchers.IO) {
            AddonTraffic.record(url)
            val request = Request.Builder().url(url)
                .header("Accept", "application/json")
                .header("User-Agent", "Melo/${BuildConfig.VERSION_NAME}")
                .apply { headers.forEach { (k, v) -> header(k, v) } }
                .method(method, body?.toRequestBody("application/json".toMediaType()))
                .build()
            AddonClient.client.newCall(request).execute().use { HttpReply(it.code, it.body?.string().orEmpty()) }
        }
}
