/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.presentation.navigation

internal fun isMainRootRoute(route: String?): Boolean = when (route) {
    Screen.Home.route,
    Screen.Explore.route,
    Screen.Search.route,
    Screen.Library.route,
    Screen.Listen.route -> true
    else -> false
}

/** The bar's tabs as routes, in their order, so a tab switch slides the way the bar reads. */
@Volatile internal var mainRootOrder: List<String> =
    listOf(Screen.Home.route, Screen.Search.route, Screen.Library.route, Screen.Listen.route, Screen.Explore.route)

internal fun mainRootRouteIndex(route: String?): Int? = mainRootOrder.indexOf(route).takeIf { it >= 0 }
