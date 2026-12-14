/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.presentation.screens

import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import `in`.melo.R
import `in`.melo.data.warm.WarmHost
import `in`.melo.data.warm.WarmStatus
import `in`.melo.presentation.icons.MeloIcons

/** The origin's warm queue, said in one line: what it holds, or that it cannot say. */
internal fun warmStatusLine(resources: android.content.res.Resources, on: Boolean, checked: Boolean, status: WarmStatus?): String = when {
    !on -> resources.getString(R.string.warm_subtitle)
    !checked -> resources.getString(R.string.warm_status_checking)
    status == null -> resources.getString(R.string.warm_status_unavailable)
    else -> resources.getString(R.string.warm_status, status.queued, status.active, status.done, status.failed)
}

/** "Prefetch my playlists": on by default, with the origin's status line under it. */
@Composable
internal fun WarmSettingsSection() {
    val resources = androidx.compose.ui.platform.LocalResources.current
    val on by WarmHost.enabled.collectAsStateWithLifecycle()
    var status by remember { mutableStateOf<WarmStatus?>(null) }
    var checked by remember { mutableStateOf(false) }
    LaunchedEffect(on) {
        checked = false
        if (on) { status = WarmHost.status(); checked = true }
    }
    SettingsSection(title = stringResource(R.string.warm_section), footer = stringResource(R.string.warm_footer)) {
        SwitchSettingItem(
            title = stringResource(R.string.warm_title),
            subtitle = warmStatusLine(resources, on, checked, status),
            checked = on,
            onCheckedChange = WarmHost::setEnabled,
            leadingIcon = { Icon(MeloIcons.CloudUpload, null, tint = MaterialTheme.colorScheme.onSurface) },
        )
    }
}
