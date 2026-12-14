/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.presentation.screens

import `in`.melo.ui.glass.backdrop.backdrops.LayerBackdrop
import androidx.compose.foundation.layout.size
import `in`.melo.ui.glass.pressShade
import `in`.melo.ui.glass.pressSink
import `in`.melo.ui.glass.rememberPressDent
import `in`.melo.presentation.icons.MeloIcons
import `in`.melo.ui.theme.MeloAlpha
import `in`.melo.data.source
import `in`.melo.presentation.utils.shareMusic
import `in`.melo.presentation.utils.spotifyShareUrl
import androidx.compose.foundation.layout.FlowRow
import `in`.melo.ui.theme.MeloStatusBarStyle
import `in`.melo.utils.formatSongCount
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp as lerpColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextGeometricTransform
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.lerp
import androidx.media3.common.util.UnstableApi
import coil.compose.AsyncImagePainter
import coil.size.Size
import androidx.compose.ui.res.stringResource
import androidx.navigation.NavHostController
import `in`.melo.MeloModel
import `in`.melo.data.Music
import `in`.melo.data.model.toSong
import `in`.melo.presentation.components.SmartImage
import `in`.melo.presentation.components.MeloIconButton
import `in`.melo.presentation.components.SongOptionsHost
import `in`.melo.presentation.components.subcomps.EnhancedSongListItem
import `in`.melo.presentation.navigation.openMusic
import `in`.melo.ui.theme.LocalMeloDarkTheme
import `in`.melo.utils.shapes.RoundedStarShape
import androidx.compose.foundation.lazy.itemsIndexed
import `in`.melo.R
import `in`.melo.data.model.Song
import `in`.melo.data.model.Album
import `in`.melo.presentation.viewmodel.PlayerViewModel
import `in`.melo.presentation.components.MeloSpinner


@androidx.annotation.OptIn(UnstableApi::class)
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun AlbumDetailScreen(
    model: MeloModel,
    navController: NavHostController,
    albumId: Long,
) {
    val ui = model.ui
    val playerViewModel = ui
    val item = remember(albumId) { ui.entity(albumId) }
    if (item == null) {
        LaunchedEffect(Unit) { navController.popBackStack() }
        return
    }
    val details by model.details.collectAsStateWithLifecycle()
    val pins by model.pins.collectAsStateWithLifecycle()
    val saved by model.favorites.collectAsStateWithLifecycle()
    val stablePlayerState by ui.stablePlayerState.collectAsStateWithLifecycle()
    LaunchedEffect(item.id) { model.loadDetail(item) }
    val detail = details[item.id]
    val current = detail?.content?.item ?: item
    var selectedSong by remember { mutableStateOf<Song?>(null) }
    val songs = remember(detail?.content?.tracks, saved) {
        detail?.content?.tracks.orEmpty().map { it.toSong(it.id in saved) }
    }
    LaunchedEffect(detail?.content?.tracks) { detail?.content?.tracks?.let(`in`.melo.data.warm.WarmHost::opened) }
    val listState = rememberLazyListState()
    val entrance = rememberEntranceRun(listState)
    val context = androidx.compose.ui.platform.LocalContext.current
    // YouTube Music albums cannot be saved to Spotify or seed a Spotify radio.
    val spotifyAlbum = current.source == `in`.melo.data.MusicSource.Spotify
    val isSaved = current.id in saved
    val isPinned = pins.any { it.id == current.id }
    val download = downloadAction(ui, current)
    val menuActions = buildList {
        add(download)
        if (spotifyAlbum) add(ActionSpec(`in`.melo.data.preferences.DetailAction.SAVE,
            if (isSaved) MeloIcons.Favorite else MeloIcons.FavoriteBorder,
            stringResource(if (isSaved) R.string.saved_remove else R.string.saved_add), { model.toggleFavorite(current) }, selected = isSaved))
        add(ActionSpec(`in`.melo.data.preferences.DetailAction.PIN,
            if (isPinned) MeloIcons.PushPinFill else MeloIcons.PushPin,
            stringResource(if (isPinned) R.string.pin_remove else R.string.pin_add_home), { ui.togglePin(current) }, selected = isPinned))
        if (spotifyAlbum) add(ActionSpec(`in`.melo.data.preferences.DetailAction.RADIO, MeloIcons.Radio, stringResource(R.string.radio_related),
            { ui.startRadio(current) { navController.openMusic(ui, it) } }))
        if (current.spotifyShareUrl() != null) add(ActionSpec(`in`.melo.data.preferences.DetailAction.SHARE, MeloIcons.Share,
            stringResource(R.string.share_item, current.title), { context.shareMusic(current) }))
    }
    CollectionDetailLayout(current, detail?.content?.total ?: songs.size, ui, navController, listState,
        trailing = { DetailMoreMenu(`in`.melo.data.preferences.DetailPage.ALBUM, menuActions, ui) }, liveBackdrop = false) {
        item(key = "album_actions") {
          Column(Modifier.pageEntrance(0, entrance)) {
            // Play loads the tracks itself, so it waits only on an album that came back empty.
            DetailPlayRow(onPlay = { ui.playItem(current) }, onShuffle = { ui.shuffleItem(current) },
                enabled = detail?.content == null || songs.isNotEmpty(),
                trailing = if (spotifyAlbum) ({
                    GlassCircleButton(
                        icon = if (isSaved) MeloIcons.Star else MeloIcons.StarBorder,
                        contentDescription = stringResource(if (isSaved) R.string.saved_remove else R.string.saved_add),
                        onClick = { model.toggleFavorite(current) },
                        size = 50.dp,
                        iconSize = 24.dp,
                    )
                }) else null)
            `in`.melo.presentation.components.CollectionDownloadProgress(ui, current)
          }
        }
        if (detail?.error != null) item { Text(detail.error, color = MaterialTheme.colorScheme.error) }
        if (songs.isEmpty() && detail?.loading != false) item {
            Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) { MeloSpinner() }
        }
        itemsIndexed(songs, key = { index, song -> "album:$index:${song.id}" }) { index, song ->
            val isCurrent = stablePlayerState.currentSong?.id == song.id
            EnhancedSongListItem(modifier = Modifier.pageEntrance(index + 1, entrance), song = song, isCurrentSong = isCurrent, trackNumber = index + 1,
                isPlaying = isCurrent && stablePlayerState.isPlaying, showAlbumArt = false,
                onMoreOptionsClick = { selectedSong = it }, onLongPress = { selectedSong = song },
                onClick = { ui.playSongs(songs, song, current.title) })
        }
    }
    SongOptionsHost(ui, navController, selectedSong, songs, current.title) { selectedSong = null }
}
