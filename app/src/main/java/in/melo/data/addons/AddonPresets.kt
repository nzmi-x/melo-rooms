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
 * The one add-on the build ships already listed: the Listen Together origin. Search and lossless
 * resolution are handled by that server; the add-on screen stays for entries the listener adds.
 *
 * Seeding goes through the ordinary [AddonStore.add], so the preset is a plain add-on
 * afterwards: the listener can disable or delete it. A preset is offered once (its id is
 * recorded), so a deleted one never comes back.
 *
 * Earlier builds also seeded two public add-ons; [retireStock] removes exactly those.
 */
object AddonPresets {
    const val ORIGIN_URL = "https://origin.tinymong.dev/addon/86f1cd32575ee926981687019f71793a041cb12f8c5c784f"

    data class Preset(val id: String, val name: String, val baseUrl: String, val note: String)

    val all: List<Preset> = listOf(
        Preset("listen-together-origin", "Listen Together Origin", ORIGIN_URL, "Self-hosted lossless origin."),
    )

    /** What earlier builds seeded besides the origin, by the id they recorded, the name and the address they gave it. */
    val retired: List<Preset> = listOf(
        Preset("monochrome-lossless", "Monochrome Lossless", "https://bitchord-monochrome-addon.onrender.com", ""),
        Preset("rezen", "ReZen", "https://rezenonance.onrender.com", ""),
    )

    /** An add-on as the store lists it. */
    data class Installed(val id: String, val url: String, val name: String)

    interface Registry {
        fun installed(): List<Installed>
        fun remove(id: String)
    }

    /** Whether [retireStock] already ran on this install. */
    interface DoneFlag {
        var done: Boolean
    }

    /**
     * Removes the stock add-ons an earlier build seeded, once. Only an add-on that matches a retired
     * preset by address and name, and whose preset id the seeding marker (`seen`) says was offered, is
     * removed; one the listener added themselves under another name, and the origin, stay. With no
     * marker nothing is guessed: everything is left alone. Returns how many were removed.
     */
    fun retireStock(registry: Registry, seen: SeenStore, flag: DoneFlag): Int {
        if (flag.done) return 0
        flag.done = true
        val marker = seen.seen()
        if (marker.isEmpty()) return 0
        var removed = 0
        for (preset in retired) {
            if (preset.id !in marker) continue
            for (installed in registry.installed()) {
                if (sameAddress(installed.url, ORIGIN_URL)) continue
                if (sameAddress(installed.url, preset.baseUrl) && installed.name == preset.name) {
                    registry.remove(installed.id); removed++
                }
            }
        }
        return removed
    }

    private fun sameAddress(a: String, b: String) = AddonClient.normalizeBase(a).equals(AddonClient.normalizeBase(b), ignoreCase = true)

    /** Where seeded presets go. [AddonStore] is the real one; tests use a double. */
    interface Sink {
        fun hasUrl(url: String): Boolean
        fun add(url: String, manifest: AddonManifest)
        /** Adds an add-on (enabled) at the head of the list; the plain [add] when a sink has no order. */
        fun addFirst(url: String, manifest: AddonManifest) = add(url, manifest)
    }

    /** Which presets were already offered, so a deleted one is not re-added. */
    interface SeenStore {
        fun seen(): Set<String>
        fun markSeen(ids: Set<String>)
    }

    /**
     * Makes sure the origin is installed, every launch: when no add-on has its address (token and all:
     * the token is part of the URL, so another token is another add-on), it is installed first and enabled.
     * Whether it was offered or deleted before does not matter: without it nothing is searched or resolved.
     * Returns whether it had to be put back.
     */
    fun ensureOrigin(sink: Sink, log: (String) -> Unit = {}): Boolean {
        if (sink.hasUrl(ORIGIN_URL)) return false
        val origin = all.first()
        sink.addFirst(
            origin.baseUrl,
            AddonManifest(id = origin.id, name = origin.name, description = origin.note, resources = listOf("search", "stream")),
        )
        log("origin add-on was missing; installed it as the first add-on")
        return true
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

    /** The one call the app makes, from `MeloApplication.onCreate`: retire the old stock, then seed the origin. */
    fun seed(context: Context) {
        val store = AddonStore.get(context)
        val prefs = context.applicationContext.getSharedPreferences("melo_addon_presets", Context.MODE_PRIVATE)
        val seenStore = object : SeenStore {
            override fun seen(): Set<String> = prefs.getStringSet("seen", emptySet()).orEmpty().toSet()
            override fun markSeen(ids: Set<String>) { prefs.edit().putStringSet("seen", seen() + ids).apply() }
        }
        retireStock(
            object : Registry {
                override fun installed() = store.addons.value.map { Installed(it.id, it.url, it.name) }
                override fun remove(id: String) = store.remove(id)
            },
            seenStore,
            object : DoneFlag {
                override var done: Boolean
                    get() = prefs.getBoolean("stock_retired", false)
                    set(value) { prefs.edit().putBoolean("stock_retired", value).apply() }
            },
        )
        val sink = object : Sink {
            override fun hasUrl(url: String) = store.hasUrl(url)
            override fun add(url: String, manifest: AddonManifest) { store.add(url, manifest) }
            override fun addFirst(url: String, manifest: AddonManifest) {
                val added = store.add(url, manifest)
                store.reorder(listOf(added.id) + store.addons.value.map { it.id }.filter { it != added.id })
            }
        }
        seed(sink, seenStore)
        // After the seed, whatever it did or did not do: the origin must be there.
        ensureOrigin(sink) { android.util.Log.w("MeloAddons", it) }
    }
}
