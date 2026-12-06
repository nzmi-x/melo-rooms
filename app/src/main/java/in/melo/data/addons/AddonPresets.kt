/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.addons

import android.content.Context

/**
 * Add-ons the build ships already listed, best first: the Listen Together origin,
 * then the public lossless add-ons as fallback.
 *
 * Seeding goes through the ordinary [AddonStore.add], so presets are plain add-ons
 * afterwards: the listener can disable, reorder or delete them. Each preset is
 * offered once (its id is recorded), so a deleted one never comes back.
 */
object AddonPresets {
    /**
     * Placeholder. naz sets the real origin host here before shipping; nothing
     * resolves until then, and the fallbacks below take over.
     */
    const val ORIGIN_URL = "https://origin.tinymong.dev/addon/86f1cd32575ee926981687019f71793a041cb12f8c5c784f"

    data class Preset(val id: String, val name: String, val baseUrl: String, val note: String)

    val all: List<Preset> = listOf(
        Preset("listen-together-origin", "Listen Together Origin", ORIGIN_URL, "Self-hosted lossless origin; asked first."),
        Preset("monochrome-lossless", "Monochrome Lossless", "https://bitchord-monochrome-addon.onrender.com", "Public lossless fallback."),
        Preset("rezen", "ReZen", "https://rezenonance.onrender.com", "Public fallback."),
    )

    /** Where seeded presets go. [AddonStore] is the real one; tests use a double. */
    interface Sink {
        fun hasUrl(url: String): Boolean
        fun add(url: String, manifest: AddonManifest)
    }

    /** Which presets were already offered, so a deleted one is not re-added. */
    interface SeenStore {
        fun seen(): Set<String>
        fun markSeen(ids: Set<String>)
    }

    fun seed(sink: Sink, seen: SeenStore) {
        val done = seen.seen()
        val offered = mutableSetOf<String>()
        for (preset in all) {
            if (preset.id in done) continue
            if (!sink.hasUrl(preset.baseUrl)) {
                sink.add(
                    preset.baseUrl,
                    AddonManifest(id = preset.id, name = preset.name, description = preset.note, resources = listOf("search", "stream")),
                )
            }
            offered += preset.id
        }
        if (offered.isNotEmpty()) seen.markSeen(offered)
    }

    /** The one call the app makes, from `MeloApplication.onCreate`. */
    fun seed(context: Context) {
        val store = AddonStore.get(context)
        val prefs = context.applicationContext.getSharedPreferences("melo_addon_presets", Context.MODE_PRIVATE)
        seed(
            object : Sink {
                override fun hasUrl(url: String) = store.hasUrl(url)
                override fun add(url: String, manifest: AddonManifest) { store.add(url, manifest) }
            },
            object : SeenStore {
                override fun seen(): Set<String> = prefs.getStringSet("seen", emptySet()).orEmpty().toSet()
                override fun markSeen(ids: Set<String>) { prefs.edit().putStringSet("seen", seen() + ids).apply() }
            },
        )
    }
}
