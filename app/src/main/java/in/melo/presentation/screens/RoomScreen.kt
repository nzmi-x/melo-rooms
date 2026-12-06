/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.presentation.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import `in`.melo.MeloModel
import `in`.melo.R
import `in`.melo.data.rooms.Pause
import `in`.melo.data.rooms.Resume
import `in`.melo.data.rooms.RoomBanner
import `in`.melo.data.rooms.RoomController
import `in`.melo.data.rooms.RoomPrefs
import `in`.melo.data.rooms.RoomSessionHost
import `in`.melo.data.rooms.Seek
import `in`.melo.data.rooms.Skip
import `in`.melo.presentation.components.MeloButton
import `in`.melo.presentation.components.MeloButtonSize
import `in`.melo.presentation.components.MeloButtonStyle
import `in`.melo.presentation.components.MeloCard
import `in`.melo.presentation.components.MeloTextField
import `in`.melo.presentation.icons.MeloIcons
import kotlinx.coroutines.launch

/** Listen together: join or create a room, see who is in it, and how closely this phone follows it. */
@Composable
fun RoomScreen(model: MeloModel, navController: NavHostController) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val ui by RoomSessionHost.ui.collectAsStateWithLifecycle()
    val prefs = remember { RoomPrefs.get(context) }
    var name by remember { mutableStateOf(prefs.displayName) }
    var code by remember { mutableStateOf(prefs.lastRoom) }
    var createFailed by remember { mutableStateOf(false) }

    SettingsScaffold(stringResource(R.string.rooms_title), navController) {
        if (ui.banner != RoomBanner.None) {
            Text(
                text = when (ui.banner) {
                    RoomBanner.Connecting -> stringResource(R.string.rooms_banner_connecting)
                    RoomBanner.Reconnecting -> stringResource(R.string.rooms_banner_reconnecting)
                    else -> stringResource(R.string.rooms_banner_error, ui.errorMessage.orEmpty())
                },
                style = MaterialTheme.typography.bodyMedium,
                color = if (ui.banner == RoomBanner.ServerError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        ui.knock?.takeIf { ui.isHost }?.let { knock ->
            MeloCard(modifier = Modifier.fillMaxWidth()) {
                androidx.compose.foundation.layout.Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.rooms_knock_text, knock.name), style = MaterialTheme.typography.titleMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        MeloButton(stringResource(R.string.rooms_knock_allow_once), { RoomSessionHost.answerKnock(context, knock.userId, allow = true) },
                            Modifier.weight(1f), size = MeloButtonSize.Medium)
                        MeloButton(stringResource(R.string.rooms_knock_allow_always), { RoomSessionHost.answerKnock(context, knock.userId, allow = true, always = true) },
                            Modifier.weight(1f), size = MeloButtonSize.Medium, style = MeloButtonStyle.Tonal)
                        MeloButton(stringResource(R.string.rooms_knock_deny), { RoomSessionHost.answerKnock(context, knock.userId, allow = false) },
                            Modifier.weight(1f), size = MeloButtonSize.Medium, style = MeloButtonStyle.Outlined)
                    }
                }
            }
        }

        if (!ui.joined) {
            SettingsSection(title = stringResource(R.string.rooms_join_title)) {
                MeloCard(modifier = Modifier.fillMaxWidth()) {
                    androidx.compose.foundation.layout.Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        MeloTextField(name, { name = it }, Modifier.fillMaxWidth(), placeholder = { Text(stringResource(R.string.rooms_name_hint)) })
                        MeloTextField(
                            code, { code = it.uppercase() }, Modifier.fillMaxWidth(),
                            placeholder = { Text(stringResource(R.string.rooms_code_hint)) },
                            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters),
                        )
                        MeloButton(stringResource(R.string.rooms_join), { RoomSessionHost.join(context, code, name) },
                            Modifier.fillMaxWidth(), enabled = code.isNotBlank())
                        MeloButton(stringResource(R.string.rooms_create), {
                            createFailed = false
                            scope.launch { RoomSessionHost.create(context, name).onFailure { createFailed = true } }
                        }, Modifier.fillMaxWidth(), style = MeloButtonStyle.Tonal)
                        if (createFailed) Text(stringResource(R.string.rooms_create_failed), color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            return@SettingsScaffold
        }

        SettingsSection(title = stringResource(R.string.rooms_now_playing), footer = ui.roomCode) {
            val track = ui.nowPlaying
            SettingsItem(
                title = track?.title ?: track?.key ?: stringResource(R.string.rooms_nothing_playing),
                subtitle = track?.artist.orEmpty(),
                leadingIcon = { Icon(MeloIcons.MusicNote, null, tint = MaterialTheme.colorScheme.secondary) },
                onClick = {},
            )
            SettingsItem(
                title = ui.driftMs?.let { stringResource(R.string.rooms_drift, it) } ?: stringResource(R.string.rooms_measuring),
                subtitle = if (ui.aligned) stringResource(R.string.rooms_aligned) else "",
                leadingIcon = { Icon(MeloIcons.Refresh, null, tint = MaterialTheme.colorScheme.secondary) },
                onClick = {},
            )
        }

        SettingsSection(title = stringResource(R.string.rooms_members, ui.members.size)) {
            ui.members.forEach { member ->
                SettingsItem(
                    title = member.name.ifBlank { member.id },
                    subtitle = if (member.id == ui.you) stringResource(R.string.rooms_you) else "",
                    leadingIcon = { Icon(MeloIcons.Person, null, tint = MaterialTheme.colorScheme.secondary) },
                    trailingIcon = { if (member.id == ui.hostId) Text(stringResource(R.string.rooms_host_badge), color = MaterialTheme.colorScheme.primary) },
                    onClick = {},
                )
            }
        }

        SettingsSection(title = stringResource(R.string.rooms_nudge_title)) {
            SliderSettingsItem(
                label = stringResource(R.string.rooms_nudge_title),
                value = ui.nudgeMs.toFloat(),
                valueRange = RoomController.NUDGE_MIN_MS.toFloat()..RoomController.NUDGE_MAX_MS.toFloat(),
                steps = 19,
                onValueChange = { RoomSessionHost.setNudge(it.toLong()) },
                valueText = { context.getString(R.string.rooms_nudge_value, it.toInt()) },
            )
        }

        SettingsSection(
            title = stringResource(R.string.rooms_host_controls),
            footer = if (ui.isHost) null else stringResource(R.string.rooms_host_only),
        ) {
            MeloCard(modifier = Modifier.fillMaxWidth()) {
                Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val host = ui.isHost
                    MeloButton(stringResource(R.string.rooms_seek_back), { RoomSessionHost.send(Seek((ui.positionMs - 10_000).coerceAtLeast(0))) },
                        enabled = host, size = MeloButtonSize.Medium, style = MeloButtonStyle.Tonal)
                    MeloButton(
                        stringResource(if (ui.playing) R.string.rooms_pause else R.string.rooms_play),
                        { RoomSessionHost.send(if (ui.playing) Pause else Resume) },
                        enabled = host, size = MeloButtonSize.Medium,
                    )
                    MeloButton(stringResource(R.string.rooms_seek_forward), { RoomSessionHost.send(Seek(ui.positionMs + 10_000)) },
                        enabled = host, size = MeloButtonSize.Medium, style = MeloButtonStyle.Tonal)
                    MeloButton(stringResource(R.string.rooms_skip), { RoomSessionHost.send(Skip) },
                        enabled = host, size = MeloButtonSize.Medium, style = MeloButtonStyle.Tonal)
                }
            }
        }

        MeloButton(stringResource(R.string.rooms_leave), { RoomSessionHost.leave() }, Modifier.fillMaxWidth(), style = MeloButtonStyle.Outlined)
    }
}
