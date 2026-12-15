/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.presentation.screens

import `in`.melo.ui.glass.backdrop.backdrops.layerBackdrop
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import coil.size.Size
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
import androidx.navigation.NavHostController
import `in`.melo.utils.formatSongCount
import androidx.compose.material3.Text
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.layout.Column
import `in`.melo.data.Music
import `in`.melo.data.model.toAlbum
import `in`.melo.presentation.components.ExpressiveScrollBar
import `in`.melo.presentation.components.MiniPlayerHeight
import `in`.melo.ui.theme.LocalMeloDarkTheme
import `in`.melo.ui.theme.LocalShowScrollbar
import `in`.melo.presentation.viewmodel.PlayerViewModel


import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun CollectionDetailLayout(
    item: Music, count: Int, ui: PlayerViewModel, navController: NavHostController,
    lazyListState: LazyListState,
    /** Buttons at the bar's right end, over the picture. */
    trailing: @Composable () -> Unit = {},
    /**
     * Whether the folded bar frosts the rows scrolling under it. The page-level backdrop recording
     * that once recorded the whole list every frame is gone; [liveBackdrop] only toggles the folded
     * bar's frosted treatment against the page colour, and the cover's edge blur stays either way
     * (see [CollectionGlass]).
     */
    liveBackdrop: Boolean = true,
    content: LazyListScope.() -> Unit,
) {
    val isDarkTheme = LocalMeloDarkTheme.current
    val settings by ui.settings.collectAsStateWithLifecycle()
    val palette = rememberPagePalette(item.imageUrl.takeIf { settings.detailPageTint }, isDarkTheme)
    val base = if (settings.detailPageTint) MaterialTheme.colorScheme.tintedBy(palette) else MaterialTheme.colorScheme
    ProvidePageChrome(palette, settings.detailPageTint)
    val window = `in`.melo.sharedui.adaptive.currentWindowLayout
    val density = LocalDensity.current
    val hasSong by ui.derivedHasSong.collectAsStateWithLifecycle()
    val fabBottomPadding by animateDpAsState(if (hasSong) MiniPlayerHeight + 16.dp else 16.dp, label = "detailBottom")
    MaterialTheme(colorScheme = base) {
        val statusBarHeight = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
        val minTopBarHeight = 64.dp + statusBarHeight
        // The cover sits behind the list and the list scrolls over it: the cover rises a fraction
        // of the scroll and fades while the title climbs, then holds under the bar. It is shown
        // whole, below the status bar, with the title under it rather than over its foot.
        // As wide as the screen on a phone; a tablet or a turned screen caps it by height, so
        // the title and the play button stay in view under it.
        val screenWidth = window.width
        val coverSize = minOf(screenWidth, window.height * `in`.melo.ui.theme.MeloLayout.ArtMaxScreenShare)
        val cover = CoverFrame(statusBarHeight, coverSize, narrow = coverSize < screenWidth - 1.dp)
        val artHeight = statusBarHeight + coverSize + 56.dp
        val artHeightPx = with(density) { (statusBarHeight + coverSize).toPx() }
        val stopPx = (artHeightPx - with(density) { minTopBarHeight.toPx() }).coerceAtLeast(1f)
        val requestSize = remember(coverSize, density.density, artHeightPx) {
            Size(with(density) { coverSize.roundToPx() }, with(density) { coverSize.roundToPx() })
        }
        val scrolledPx by remember(stopPx) {
            derivedStateOf {
                if (lazyListState.firstVisibleItemIndex == 0) lazyListState.firstVisibleItemScrollOffset.toFloat() else stopPx
            }
        }
        val collapseFraction by remember(stopPx) { derivedStateOf { (scrolledPx / stopPx).coerceIn(0f, 1f) } }
        val album = item.toAlbum()
        val metaLine = listOfNotNull(album.year.takeIf { it > 0 }?.toString(), formatSongCount(count)).joinToString(" · ")

        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
            val showScrollBar = LocalShowScrollbar.current && collapseFraction > 0.95f &&
                (lazyListState.canScrollForward || lazyListState.canScrollBackward)
            val glass = CollectionGlass.of(liveBackdrop, blurAllowed = !settings.disableBlur)
            val listBackdrop = rememberPageBackdrop(blurAllowed = glass.recordsList)
            Box(
                Modifier
                    .fillMaxSize()
                    .then(if (listBackdrop != null) Modifier.layerBackdrop(listBackdrop) else Modifier),
            ) {
                ArtistArtLayer(
                    url = item.imageUrl,
                    artHeight = artHeight,
                    requestSize = requestSize,
                    scrolled = { scrolledPx },
                    stop = stopPx,
                    wash = MaterialTheme.colorScheme.background,
                    soften = glass.softensCoverEdge,
                    cover = cover,
                )
                LazyColumn(
                    state = lazyListState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        top = 0.dp,
                        // Song rows carry their own 16dp inset, so their artwork lines up with the
                        // title and back button; header items add the same gutter themselves.
                        start = 0.dp,
                        end = if (showScrollBar) 8.dp else 0.dp,
                        bottom = fabBottomPadding + 80.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(`in`.melo.presentation.components.listSpacing()),
                ) {
                    item(key = "collection_header") {
                        Box(Modifier.fillMaxWidth().padding(top = statusBarHeight + coverSize), contentAlignment = Alignment.BottomCenter) {
                            Column(
                                Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(top = 4.dp, bottom = 12.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Text(
                                    text = album.title,
                                    style = MaterialTheme.typography.displaySmall,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    textAlign = TextAlign.Center,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                if (album.artist.isNotBlank()) Text(
                                    text = album.artist,
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.primary,
                                    textAlign = TextAlign.Center,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = metaLine,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                    content()
                }
            }
            if (showScrollBar) {
                ExpressiveScrollBar(
                    listState = lazyListState,
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .padding(top = minTopBarHeight + 12.dp, bottom = fabBottomPadding + 80.dp),
                )
            }
            CustomCollapsingTopBar(
                title = album.title,
                collapseFraction = collapseFraction,
                height = minTopBarHeight,
                artTopLuminance = palette.topLuminance,
                listBackdrop = listBackdrop,
                onBackPressed = { navController.popBackStack() },
                trailing = trailing,
            )
        }
    }
}
