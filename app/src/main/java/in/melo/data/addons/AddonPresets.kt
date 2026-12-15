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
import android.util.Log

/**
 * The one add-on this build ships already listed: the self-hosted lossless origin. It is an
 * ordinary entry in [AddonStore] (the listener can disable or reorder it), but it is put back at
 * every launch when it is missing, and listed once when copies of it piled up.
 */
object AddonPresets {
    const val ORIGIN_URL = "https://origin.tinymong.dev/addon/86f1cd32575ee926981687019f71793a041cb12f8c5c784f"
    const val ORIGIN_ID = "melo-origin"
    const val ORIGIN_NAME = "Melo Origin"
    private const val ORIGIN_NOTE = "Self-hosted lossless origin."
    private const val SERVICE_PATH = "/addon/"

    /** What the store holds without a manifest fetch: the origin answers search and stream. */
    val originManifest: AddonManifest
        get() = AddonManifest(id = ORIGIN_ID, name = ORIGIN_NAME, description = ORIGIN_NOTE, resources = listOf("search", "stream"))

    /** An add-on as the store lists it, reduced to what the repair needs. */
    data class Installed(val id: String, val url: String, val name: String, val enabled: Boolean = true)

    /** The store, as seen by the repair. [AddonStore] is the real one; tests use a double. */
    interface Registry {
        fun installed(): List<Installed>
        fun remove(id: String)
        /** Adds an enabled add-on at the head of the list. */
        fun addFirst(url: String, manifest: AddonManifest)
        /** Sets enabled on [id]; default no-op for doubles that do not model it. */
        fun setEnabled(id: String, enabled: Boolean) = Unit
    }

    /** Scheme and host lowercased, the address as [AddonClient.normalizeBase] keeps it, query and fragment ignored. */
    internal fun key(url: String): String {
        val base = AddonClient.normalizeBase(url.trim().substringBefore('#').substringBefore('?'))
        val split = base.indexOf("://")
        if (split < 0) return base
        val rest = base.substring(split + 3)
        val slash = rest.indexOf('/')
        val host = (if (slash < 0) rest else rest.substring(0, slash)).lowercase()
        return base.substring(0, split).lowercase() + "://" + host + (if (slash < 0) "" else rest.substring(slash))
    }

    /** Same add-on by address, the way [AddonStore.hasUrl] tells them apart. */
    fun same(a: String, b: String): Boolean = key(a).equals(key(b), ignoreCase = true)

    private fun serviceOf(url: String): String? {
        val k = key(url)
        val split = k.indexOf("://").takeIf { it >= 0 } ?: return null
        val slash = k.indexOf('/', split + 3).takeIf { it >= 0 } ?: return null
        return k.substring(0, slash).takeIf { k.startsWith(SERVICE_PATH, slash) }
    }

    /**
     * Whether [entry] is the origin: its exact address, or the same service under another token
     * (an older token is still the origin).
     */
    fun isOrigin(entry: Installed): Boolean =
        same(entry.url, ORIGIN_URL) || serviceOf(entry.url)?.equals(serviceOf(ORIGIN_URL), ignoreCase = true) == true

    /** Whether a store entry is the origin, for the settings screen. */
    fun isOrigin(config: AddonConfig): Boolean = isOrigin(Installed(config.id, config.url, config.name, config.enabled))

    /**
     * Puts the origin in when no add-on has its exact address (the token is part of it). Returns
     * whether it had to be put back. A disabled origin is still there and stays as the listener left it.
     */
    fun ensureOrigin(registry: Registry, log: (String) -> Unit = {}): Boolean {
        val installed = registry.installed()
        if (installed.any { same(it.url, ORIGIN_URL) }) return false
        // Replacing a disabled old-token origin: the replacement stays disabled (user's choice).
        val replacedDisabled = installed.filter(::isOrigin).any { !it.enabled } && installed.none { it.enabled && isOrigin(it) }
        registry.addFirst(ORIGIN_URL, originManifest)
        if (replacedDisabled) {
            registry.installed().firstOrNull { same(it.url, ORIGIN_URL) }?.let { registry.setEnabled(it.id, false) }
        }
        log("origin add-on was missing; installed it as the first add-on")
        return true
    }

    /**
     * The ids to delete so every add-on is listed once. Of the origin's entries the first enabled one
     * with the exact address stays (else the first exact one, else the first enabled, else the first);
     * of any other address listed more than once, the first enabled entry stays.
     */
    fun duplicates(entries: List<Installed>): Set<String> {
        val drop = mutableSetOf<String>()
        val origins = entries.filter(::isOrigin)
        if (origins.size > 1) {
            val keep = origins.firstOrNull { it.enabled && same(it.url, ORIGIN_URL) }
                ?: origins.firstOrNull { same(it.url, ORIGIN_URL) }
                ?: origins.firstOrNull { it.enabled } ?: origins.first()
            drop += origins.filter { it !== keep }.map { it.id }
        }
        val rest = entries.filter { it.id !in drop && !isOrigin(it) }.groupBy { key(it.url).lowercase() }
        for ((_, group) in rest) {
            if (group.size < 2) continue
            val keep = group.firstOrNull { it.enabled } ?: group.first()
            drop += group.filter { it !== keep }.map { it.id }
        }
        return drop
    }

    /**
     * The startup repair, safe to run any number of times: the origin is put back when missing,
     * then every copy is dropped. Returns how many entries were removed.
     */
    @Synchronized
    fun repair(registry: Registry, log: (String) -> Unit = {}): Int {
        ensureOrigin(registry, log)
        val drop = duplicates(registry.installed())
        drop.forEach(registry::remove)
        if (drop.isNotEmpty()) log("removed ${drop.size} duplicate add-on entr${if (drop.size == 1) "y" else "ies"}")
        return drop.size
    }

    /** The one call the app makes, from `MeloApplication.onCreate`. [AddonStore] reads its list when it is made. */
    fun install(context: Context) {
        val store = AddonStore.get(context)
        repair(object : Registry {
            override fun installed() = store.addons.value.map { Installed(it.id, it.url, it.name, it.enabled) }
            override fun remove(id: String) = store.remove(id)
            override fun addFirst(url: String, manifest: AddonManifest) {
                val added = store.add(url, manifest)
                store.reorder(listOf(added.id) + store.addons.value.map { it.id }.filter { it != added.id })
            }
            override fun setEnabled(id: String, enabled: Boolean) = store.setEnabled(id, enabled)
        }) { Log.w("MeloAddons", it) }
    }
}
