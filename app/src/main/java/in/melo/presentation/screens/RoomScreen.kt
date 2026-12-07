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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.ui.draw.clip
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
import `in`.melo.R
import `in`.melo.data.rooms.BotCardModel
import `in`.melo.data.rooms.ClockLine
import `in`.melo.data.rooms.LinkStatus
import `in`.melo.data.rooms.RoomDebug
import `in`.melo.data.rooms.clockLine
import `in`.melo.data.rooms.BotState
import `in`.melo.data.rooms.Pause
import `in`.melo.data.rooms.Play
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

/**
 * The Rooms half of the Listen tab: create or join a room, then the room card with who is in it,
 * what plays, how closely this phone follows, and the host's controls.
 * [ensureName] runs its action once the listener has a display name (asking for one if not).
 */
@Composable
fun ColumnScope.RoomsContent(ensureName: (proceed: () -> Unit) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val ui by RoomSessionHost.ui.collectAsStateWithLifecycle()
    val prefs = remember { RoomPrefs.get(context) }
    var code by remember { mutableStateOf(prefs.lastRoom) }
    var createError by remember { mutableStateOf<String?>(null) }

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
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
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
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    MeloTextField(
                        code, { code = it.uppercase() }, Modifier.fillMaxWidth(),
                        placeholder = { Text(stringResource(R.string.rooms_code_hint)) },
                        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters),
                    )
                    MeloButton(stringResource(R.string.rooms_join), { ensureName { RoomSessionHost.join(context, code) } },
                        Modifier.fillMaxWidth(), enabled = code.isNotBlank())
                    MeloButton(stringResource(R.string.rooms_create), {
                        createError = null
                        ensureName {
                            scope.launch { RoomSessionHost.create(context).onFailure { createError = it.message ?: it.javaClass.simpleName } }
                        }
                    }, Modifier.fillMaxWidth(), style = MeloButtonStyle.Tonal)
                    createError?.let {
                        Text("${stringResource(R.string.rooms_create_failed)}: $it", color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        return
    }

    SettingsSection(title = ui.title, footer = ui.roomCode) {
        val track = ui.nowPlaying
        SettingsItem(
            title = track?.title ?: track?.key ?: stringResource(R.string.rooms_nothing_playing),
            subtitle = track?.artist.orEmpty(),
            leadingIcon = { Icon(MeloIcons.MusicNote, null, tint = MaterialTheme.colorScheme.secondary) },
            onClick = {},
        )
        SettingsItem(
            title = when (val line = ui.clockLine) {
                is ClockLine.Drift -> stringResource(R.string.rooms_drift, line.ms)
                is ClockLine.Offset -> stringResource(R.string.rooms_clock_offset, line.ms.toInt())
                ClockLine.Measuring -> stringResource(R.string.rooms_measuring)
            },
            subtitle = if (ui.aligned) stringResource(R.string.rooms_aligned) else "",
            leadingIcon = { Icon(MeloIcons.Refresh, null, tint = MaterialTheme.colorScheme.secondary) },
            onClick = {},
        )
    }
    val link by RoomSessionHost.playerLink.collectAsStateWithLifecycle()
    Text(
        when (val l = link) {
            LinkStatus.Ok -> stringResource(R.string.rooms_player_link_ok)
            LinkStatus.Connecting -> stringResource(R.string.rooms_player_link_connecting)
            is LinkStatus.Failed -> stringResource(R.string.rooms_player_link_failed, l.reason)
        },
        color = if (link is LinkStatus.Failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.labelSmall,
    )
    if (RoomDebug.enabled) {
        val stats by RoomSessionHost.mirrorStats.collectAsStateWithLifecycle()
        Text(
            RoomDebug.line(ui.you, ui.hostId, ui.isHost, stats),
            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
            style = MaterialTheme.typography.labelSmall,
        )
    }
    ui.skippedTitle?.let {
        Text(stringResource(R.string.rooms_skipped, it), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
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

    if (ui.queue.isNotEmpty()) {
        SettingsSection(title = stringResource(R.string.rooms_queue)) {
            ui.queue.forEachIndexed { i, queued ->
                SettingsItem(
                    title = queued.title ?: queued.key,
                    subtitle = queued.artist.orEmpty(),
                    leadingIcon = { Icon(if (i == ui.index) MeloIcons.MusicNote else MeloIcons.Check, null,
                        tint = if (i == ui.index) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline) },
                    onClick = {},
                )
            }
        }
    }

    val selectedChannel by RoomSessionHost.selectedChannel.collectAsStateWithLifecycle()
    BotCard(ui.bot, ui.isHost, ui.botRefreshing, selectedChannel, ui.roomCode)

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
                    { RoomSessionHost.send(if (ui.playing) Pause else if (ui.index < 0 && ui.queue.isNotEmpty()) Play(0) else Resume) },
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

/**
 * The Discord bot's card: its state for everyone, and the host's controls (volume on release,
 * mute, Start/Stop). With no bot it says so and, for the host, offers to start one.
 */
@Composable
fun BotCard(bot: BotState?, isHost: Boolean, refreshing: Boolean = false, selectedChannel: String? = null, currentRoom: String? = null) {
    val model = BotCardModel.of(bot, isHost, selectedChannel, currentRoom)
    val context = LocalContext.current
    SettingsSection(title = stringResource(R.string.bot_title)) {
        MeloCard(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (!model.present) {
                    Text(stringResource(R.string.bot_none), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.bot_none_hint), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                } else {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            Box(Modifier.size(10.dp).clip(CircleShape).background(
                                if (model.connected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline))
                            Text(stringResource(if (model.connected) R.string.bot_connected else R.string.bot_disconnected),
                                style = MaterialTheme.typography.titleMedium)
                        }
                        if (model.refreshVisible) {
                            if (refreshing) {
                                androidx.compose.material3.CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                            } else {
                                androidx.compose.material3.IconButton(onClick = { RoomSessionHost.botRefresh() }) {
                                    Icon(MeloIcons.Refresh, stringResource(R.string.bot_refresh), tint = MaterialTheme.colorScheme.secondary)
                                }
                            }
                        }
                    }
                    model.currentChannel?.let { ch ->
                        Text(
                            if (ch.members != null) stringResource(R.string.bot_channel_line, ch.name, ch.members) else ch.name,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    if (model.pickerVisible) {
                        Text(stringResource(R.string.bot_channel_pick), style = MaterialTheme.typography.labelLarge)
                        model.channels.forEach { ch ->
                            Row(
                                Modifier.fillMaxWidth().clickable { RoomSessionHost.selectChannel(ch.id) },
                                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                            ) {
                                androidx.compose.material3.RadioButton(selected = ch.id == model.selectedChannelId, onClick = { RoomSessionHost.selectChannel(ch.id) })
                                Text(stringResource(R.string.bot_channel_line, ch.name, ch.members), style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                        if (model.hiddenChannels > 0) {
                            Text(stringResource(R.string.bot_channels_hidden, model.hiddenChannels), style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    Text(
                        if (model.elsewhereRoom != null) stringResource(R.string.bot_in_room, model.elsewhereRoom)
                        else stringResource(if (model.following) R.string.bot_following else R.string.bot_not_following),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    if (model.controlsVisible) {
                        var dragging by remember { mutableStateOf<Float?>(null) }
                        SliderSettingsItem(
                            label = stringResource(R.string.bot_volume),
                            value = dragging ?: model.volume.toFloat(),
                            valueRange = 0f..100f,
                            steps = 0,
                            onValueChange = { dragging = it },
                            onValueChangeFinished = { dragging?.let { RoomSessionHost.botVolume(it.toInt()) }; dragging = null },
                            valueText = { "${it.toInt()}%" },
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            Text(stringResource(R.string.bot_mute), style = MaterialTheme.typography.bodyLarge)
                            Switch(checked = model.muted, onCheckedChange = { RoomSessionHost.botMute(it) })
                        }
                    } else {
                        Text("${stringResource(R.string.bot_volume)}: ${model.volume}%" + if (model.muted) " · ${stringResource(R.string.bot_mute)}" else "",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                when (model.toggle) {
                    BotCardModel.Toggle.Start -> MeloButton(stringResource(if (model.moveHere) R.string.bot_move_here else R.string.bot_start),
                        { RoomSessionHost.botStart() }, Modifier.fillMaxWidth(), enabled = model.startEnabled, size = MeloButtonSize.Medium)
                    BotCardModel.Toggle.Stop -> MeloButton(stringResource(R.string.bot_stop), { RoomSessionHost.botStop() }, Modifier.fillMaxWidth(),
                        size = MeloButtonSize.Medium, style = MeloButtonStyle.Tonal)
                    null -> Unit
                }
            }
        }
    }
}
