/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.presentation.components

import `in`.melo.presentation.icons.MeloIcons
import `in`.melo.ui.theme.MeloAlpha
import `in`.melo.ui.theme.MeloLayout
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import `in`.melo.R
import `in`.melo.playback.DownloadCenter

/** The downloads map as one shared State, collected once; the State object itself never changes. */
val LocalDownloads = androidx.compose.runtime.staticCompositionLocalOf<androidx.compose.runtime.State<Map<String, `in`.melo.playback.DownloadedTrack>>> {
    androidx.compose.runtime.mutableStateOf(emptyMap())
}

/** A track's stored state is independent of the album or playlist currently displaying it. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@Composable
fun TrackDownloadIndicator(trackId: String, title: String) {
    // One collector for the whole app (LocalDownloads); a row only reads its own entry, so appearing
    // while scrolling starts no coroutine and a progress tick recomposes only the row it belongs to.
    val all = LocalDownloads.current
    val entryState = remember(trackId, all) { derivedStateOf { all.value[trackId] } }
    val entry = entryState.value ?: return
    val label = when {
        entry.isComplete -> stringResource(R.string.track_download_complete, title)
        entry.failed -> stringResource(R.string.track_download_failed, title)
        entry.paused -> stringResource(R.string.track_download_paused, title)
        entry.queued -> stringResource(R.string.track_download_queued, title)
        else -> stringResource(R.string.track_download_progress, title, entry.percent.toInt().coerceIn(0, 99))
    }
    val modifier = Modifier.size(18.dp)
    when {
        entry.isComplete -> Icon(MeloIcons.Downloaded, label, modifier, tint = MaterialTheme.colorScheme.primary)
        entry.failed -> Icon(MeloIcons.ErrorOutline, label, modifier, tint = MaterialTheme.colorScheme.error)
        entry.paused || (!entry.queued && entry.percent > 0f) -> MeloProgressRing(
            progress = { entry.percent / 100f }, modifier = modifier.semantics { contentDescription = label },
            trackColor = MaterialTheme.colorScheme.primary.copy(alpha = MeloAlpha.Divider),
        )
        else -> MeloSpinner(modifier = modifier.semantics { contentDescription = label })
    }
    Spacer(Modifier.width(MeloLayout.Space2))
}
