/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data

import java.util.concurrent.CopyOnWriteArrayList

/**
 * Whether a list is being scrolled right now. Background look-ahead work (warming, looking for a
 * better copy) waits for it to be false, so a fling is never competing with network and CPU work.
 */
class ScrollGate {
    @Volatile var scrolling: Boolean = false
        private set
    private val idleListeners = CopyOnWriteArrayList<() -> Unit>()

    fun setScrolling(value: Boolean) {
        if (scrolling == value) return
        scrolling = value
        if (!value) idleListeners.forEach { it() }
    }

    /** Called each time scrolling stops. */
    fun onIdle(listener: () -> Unit) { idleListeners += listener }

    companion object {
        /** The app's one gate; list screens feed it. */
        val shared = ScrollGate()
    }
}
