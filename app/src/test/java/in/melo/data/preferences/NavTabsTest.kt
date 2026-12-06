/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.data.preferences

import `in`.melo.data.preferences.AppSettings.Companion.TAB_EXPLORE
import `in`.melo.data.preferences.AppSettings.Companion.TAB_HOME
import `in`.melo.data.preferences.AppSettings.Companion.TAB_LIBRARY
import `in`.melo.data.preferences.AppSettings.Companion.TAB_LISTEN
import `in`.melo.data.preferences.AppSettings.Companion.TAB_SEARCH
import `in`.melo.presentation.navigation.Screen
import `in`.melo.presentation.navigation.isMainRootRoute
import `in`.melo.presentation.navigation.mainRootOrder
import org.junit.Assert.assertEquals
import org.junit.Test

class NavTabsTest {
    @Test fun exploreIsOffTheBarByDefault() {
        assertEquals(listOf(TAB_HOME, TAB_SEARCH, TAB_LIBRARY, TAB_LISTEN), AppSettings().navBarTabs())
    }

    @Test fun startFallsBackToTheFirstTabWhenTheChosenOneIsOff() {
        assertEquals(TAB_HOME, AppSettings(defaultTab = TAB_EXPLORE).startTab())
        assertEquals(TAB_EXPLORE, AppSettings(defaultTab = TAB_EXPLORE).withNavTabShown(TAB_EXPLORE, true).startTab())
    }

    @Test fun movingSwapsNeighboursAndStopsAtTheEnds() {
        val moved = AppSettings().withNavTabMoved(TAB_LIBRARY, -1)
        assertEquals(listOf(TAB_HOME, TAB_LIBRARY, TAB_SEARCH, TAB_LISTEN), moved.navBarTabs())
        assertEquals(moved, moved.withNavTabMoved(TAB_HOME, -1))
    }

    @Test fun homeAndLibraryCannotBeHidden() {
        val s = AppSettings().withNavTabShown(TAB_HOME, false).withNavTabShown(TAB_LIBRARY, false)
        assertEquals(listOf(TAB_HOME, TAB_SEARCH, TAB_LIBRARY, TAB_LISTEN), s.navBarTabs())
    }

    @Test fun listenTabFollowsTheOldPodcastsSwitch() {
        val off = AppSettings(podcastsEnabled = false, audiobooksEnabled = true)
        assertEquals(listOf(TAB_HOME, TAB_SEARCH, TAB_LIBRARY), off.navBarTabs())
        assertEquals(listOf(TAB_HOME, TAB_SEARCH, TAB_LIBRARY, TAB_LISTEN), off.copy(podcastsEnabled = true).navBarTabs())
    }

    @Test fun podcastsIsNoLongerATab() {
        assertEquals(false, "podcasts" in AppSettings.ALL_NAV_TABS)
        assertEquals(false, "podcasts" in AppSettings().navBarTabs())
    }

    @Test fun anOldSavedBarKeepsItsPlaceForListen() {
        val saved = AppSettings().toJson()
            .put("navTabOrder", "home,podcasts,search,library,explore")
            .put("hiddenNavTabs", "explore,podcasts")
            .put("defaultTab", "podcasts")
        val s = AppSettings.fromJson(saved)
        assertEquals(listOf(TAB_HOME, TAB_LISTEN, TAB_SEARCH, TAB_LIBRARY, AppSettings.TAB_EXPLORE), s.navTabOrderList())
        assertEquals(false, s.navTabShown(TAB_LISTEN))
        assertEquals(listOf(TAB_HOME, TAB_SEARCH, TAB_LIBRARY), s.navBarTabs())
        assertEquals(TAB_HOME, s.startTab()) // its start tab was hidden, so the first one opens
        assertEquals(TAB_LISTEN, AppSettings.fromJson(AppSettings().toJson().put("defaultTab", "podcasts")).defaultTab)
    }

    @Test fun listenRouteReplacesPodcastsAmongTheMainRoutes() {
        assertEquals(true, isMainRootRoute(Screen.Listen.route))
        assertEquals(false, isMainRootRoute(Screen.Podcasts.route))
        assertEquals(true, Screen.Listen.route in mainRootOrder)
        assertEquals(false, Screen.Podcasts.route in mainRootOrder)
    }

    @Test fun savedSettingsKeepTheBar() {
        val s = AppSettings().withNavTabMoved(TAB_LISTEN, -2).withNavTabShown(TAB_SEARCH, false).copy(podcastsEnabled = false)
        assertEquals(s.navBarTabs(), AppSettings.fromJson(s.toJson()).navBarTabs())
        assertEquals(false, AppSettings.fromJson(s.toJson()).podcastsEnabled)
    }
}
