/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.downloads

import android.content.Context
import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.FileDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import `in`.melo.data.addons.AddonClient
import `in`.melo.data.addons.AddonStore
import `in`.melo.playback.DownloadCenter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File

/** One shared metadata file for every download, next to Melo's own download list. */
object DownloadQualities {
    @Volatile private var instance: DownloadQualityStore? = null
    fun get(context: Context): DownloadQualityStore = instance ?: synchronized(this) {
        instance ?: DownloadQualityStore(File(context.applicationContext.noBackupFilesDir, "download-quality.json")).also { instance = it }
    }
}

/** `POST /upgrade/{key}` and `GET /library/{key}` on the origin add-on (its base address carries the token). */
class OriginLibraryClient(private val base: String) : UpgradeOrigin {
    private fun url(vararg segments: String) =
        AddonClient.normalizeBase(base).toHttpUrl().newBuilder().apply { segments.forEach(::addPathSegment) }.build()

    override suspend fun upgrade(key: String): UpgradeResult = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(url("upgrade", key)).post("".toRequestBody()).build()
        AddonClient.client.newCall(request).execute().use { response ->
            check(response.isSuccessful) { "origin answered ${response.code}" }
            UpgradeResult.parse(response.body.string()) ?: error("unreadable upgrade answer")
        }
    }

    /** Fetches the origin's copy of [key] into [into]; true when it looks like a FLAC file. */
    suspend fun fetch(key: String, into: File): Boolean = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(url("library", key)).get().build()
        AddonClient.client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return@use false
            response.body.byteStream().use { input -> into.outputStream().use { input.copyTo(it) } }
            into.length() > 4 && into.inputStream().use { s -> ByteArray(4).also { s.read(it) } }.decodeToString() == "fLaC"
        }
    }
}

/**
 * Swaps a stored add-on file for the origin's improved copy: fetched whole into a temp
 * file and verified first, then written over the cache entry. The stored file is only
 * touched once the new one is known good. The swap itself (remove, then write) is
 * quick but is not a single filesystem operation.
 */
@UnstableApi
class CacheFileReplacer(private val context: Context, private val client: OriginLibraryClient) : FileReplacer {
    override suspend fun replace(trackId: String, record: DownloadQualityRecord, to: DownloadedQuality): Boolean {
        val key = record.addonKey ?: return false
        val cacheKey = record.cacheKey ?: return false
        val temp = File.createTempFile("refresh", ".flac", context.cacheDir)
        try {
            if (!client.fetch(key, temp)) return false
            withContext(Dispatchers.IO) {
                val cache = DownloadCenter.cache(context)
                cache.removeResource(cacheKey)
                val source = CacheDataSource(cache, FileDataSource())
                CacheWriter(source, DataSpec.Builder().setUri(Uri.fromFile(temp)).setKey(cacheKey).build(), null, null).cache()
            }
            return true
        } finally {
            temp.delete()
        }
    }
}

/** What the "Refresh lossless" button runs. */
@UnstableApi
object LosslessRefreshRunner {
    /** Null when no origin add-on is set up. */
    suspend fun run(context: Context): RefreshReport? {
        val policy = LosslessDownloadPolicy()
        val origin = AddonStore.get(context).addons.value.firstOrNull(policy::isOrigin)
            ?: return null
        val client = OriginLibraryClient(origin.url)
        return LosslessRefresher(
            store = DownloadQualities.get(context),
            origin = client,
            replacer = CacheFileReplacer(context, client),
            originAddonId = { origin.id },
            freeBytes = { context.noBackupFilesDir.usableSpace },
            policy = policy,
        ).run()
    }
}
