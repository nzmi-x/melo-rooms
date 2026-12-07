/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.presentation.screens

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import `in`.melo.presentation.icons.MeloIcons
import androidx.compose.material3.Icon
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import `in`.melo.MeloModel
import `in`.melo.R
import `in`.melo.data.friends.Friend
import `in`.melo.data.friends.FriendStatus
import `in`.melo.data.friends.RoomPolicy
import `in`.melo.data.friends.FriendsHost
import `in`.melo.data.friends.FriendsPresentation
import `in`.melo.data.friends.JoinState
import `in`.melo.data.rooms.RoomSessionHost
import `in`.melo.presentation.components.MeloButton
import `in`.melo.presentation.components.MeloButtonSize
import `in`.melo.presentation.components.MeloButtonStyle
import `in`.melo.presentation.components.MeloCard
import `in`.melo.presentation.navigation.Screen
import `in`.melo.presentation.navigation.navigateSafely
import `in`.melo.ui.glass.MeloAlertDialog
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The Listen tab's list: your own room first (who may enter, and whom you invited), then every friend
 * with their status and what they are playing. Rooms are joined by their owner; no code is shown or asked for.
 * [ensureName] runs its action once the listener has a display name.
 */
@Composable
fun ColumnScope.FriendsContent(ensureName: (proceed: () -> Unit) -> Unit, onMessage: (String) -> Unit = {}) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val wired = remember { FriendsHost.get(context) }
    val repo = wired.repository
    val ui by repo.state.collectAsStateWithLifecycle()
    val join by wired.join.state.collectAsStateWithLifecycle()
    val room by RoomSessionHost.ui.collectAsStateWithLifecycle()
    var joiningOwner by rememberSaveable { mutableStateOf<String?>(null) }
    var inviting by remember { mutableStateOf(false) }

    // Friends need an identity, which needs a name: nothing is asked of the server before there is one.
    // Refreshed every few seconds while this tab is on screen, and at once on return to the foreground.
    val name = `in`.melo.data.rooms.RoomIdentity.current(context)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    LaunchedEffect(name, lifecycle) {
        if (name != null) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) { repo.poll() }
    }

    val notAllowed = stringResource(R.string.friends_not_allowed)
    val timedOut = stringResource(R.string.friends_join_timed_out)
    val failed = stringResource(R.string.friends_join_failed)
    LaunchedEffect(join) {
        when (val s = join) {
            is JoinState.Admitted -> {
                joiningOwner?.let { RoomSessionHost.joinOwner(context, it, s.admitToken) }
                wired.join.dismiss()
            }
            JoinState.Denied -> { Toast.makeText(context, notAllowed, Toast.LENGTH_SHORT).show(); wired.join.dismiss() }
            JoinState.TimedOut -> { Toast.makeText(context, timedOut, Toast.LENGTH_SHORT).show(); wired.join.dismiss() }
            is JoinState.Failed -> { Toast.makeText(context, failed, Toast.LENGTH_SHORT).show(); wired.join.dismiss() }
            else -> Unit
        }
    }

    if (name == null) {
        MeloButton(stringResource(R.string.listen_set_name), { ensureName {} }, Modifier.fillMaxWidth(), style = MeloButtonStyle.Tonal)
    }
    if (ui.error) Text(
        stringResource(R.string.friends_error_detail, ui.errorDetail ?: stringResource(R.string.friends_error)),
        color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
    )
    // A refused policy or invite: the status and the path, in the app's snackbar.
    LaunchedEffect(ui.actionError) { ui.actionError?.let(onMessage) }

    ui.me?.takeIf { name != null }?.let { me ->
        MyRoomRow(
            policy = ui.roomPolicy,
            inRoom = room.joined,
            onPolicy = { policy -> scope.launch { repo.setRoomPolicy(policy) } },
            onOpen = { ensureName { RoomSessionHost.joinOwner(context, me.userId) } },
            onInvite = { inviting = true },
        )
    }

    if (ui.loaded && ui.friends.isEmpty() && !ui.error) {
        // Nobody else yet: say so, and show who this device is so a friend can check they registered.
        Text(stringResource(R.string.friends_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
        ui.me?.let { me ->
            Text(stringResource(R.string.friends_you_are, me.name), style = MaterialTheme.typography.titleMedium)
        }
    }
    ui.friends.forEach { friend ->
        FriendRow(friend, invited = FriendsPresentation.invitedMarker(friend, ui.invited), onJoin = {
            ensureName {
                joiningOwner = friend.userId
                // A room that asks first is knocked on and admitted by its owner; every other room is entered by its owner too.
                if (FriendsPresentation.needsKnock(friend)) wired.join.join(friend.userId)
                else RoomSessionHost.joinOwner(context, friend.userId)
            }
        })
    }

    if (inviting) {
        MeloAlertDialog(
            onDismissRequest = { inviting = false },
            title = { Text(stringResource(R.string.friends_invite_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (ui.friends.isEmpty()) Text(stringResource(R.string.friends_invite_none))
                    ui.friends.forEach { friend ->
                        val invited = friend.userId in ui.invited
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(friend.name.ifBlank { friend.userId }, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                            if (invited) Text(stringResource(R.string.friends_invited), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
                            else MeloButton(stringResource(R.string.friends_invite), { scope.launch { repo.invite(friend.userId) } }, size = MeloButtonSize.Medium, style = MeloButtonStyle.Tonal)
                        }
                    }
                }
            },
            confirmButton = { MeloButton(stringResource(R.string.common_close), { inviting = false }, size = MeloButtonSize.Medium) },
        )
    }

    if (join is JoinState.Waiting || join is JoinState.Knocking) {
        MeloAlertDialog(
            onDismissRequest = { wired.join.cancel() },
            title = { Text(stringResource(R.string.friends_waiting_title)) },
            text = { Text(stringResource(R.string.friends_waiting_text)) },
            confirmButton = {
                MeloButton(stringResource(R.string.common_cancel), { wired.join.cancel() }, size = MeloButtonSize.Medium, style = MeloButtonStyle.Tonal)
            },
        )
    }
}

/** Your own room: who may enter, and (when private) whom you invite. */
@Composable
private fun MyRoomRow(policy: RoomPolicy?, inRoom: Boolean, onPolicy: (RoomPolicy) -> Unit, onOpen: () -> Unit, onInvite: () -> Unit) {
    MeloCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (policy == RoomPolicy.Private) Icon(MeloIcons.Lock, null, tint = MaterialTheme.colorScheme.secondary)
                Text(stringResource(R.string.friends_my_room), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                if (policy == RoomPolicy.Private) MeloButton(stringResource(R.string.friends_invite), onInvite, size = MeloButtonSize.Medium, style = MeloButtonStyle.Tonal)
                if (!inRoom) MeloButton(stringResource(R.string.friends_open_my_room), onOpen, size = MeloButtonSize.Medium)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(
                    RoomPolicy.Public to R.string.room_policy_public,
                    RoomPolicy.Ask to R.string.room_policy_ask,
                    RoomPolicy.Private to R.string.room_policy_private,
                ).forEach { (value, label) ->
                    MeloButton(
                        stringResource(label), { onPolicy(value) }, Modifier.weight(1f), size = MeloButtonSize.Medium,
                        style = if (policy == value) MeloButtonStyle.Primary else MeloButtonStyle.Outlined,
                    )
                }
            }
        }
    }
}

@Composable
private fun FriendRow(friend: Friend, invited: Boolean, onJoin: () -> Unit) {
    val line = FriendsPresentation.nowPlaying(friend)
    val status = FriendsPresentation.status(friend)
    MeloCard(modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(
                Modifier.size(10.dp).clip(CircleShape)
                    .background(if (friend.online) Color(0xFF34C759) else MaterialTheme.colorScheme.outline)
            )
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(friend.name.ifBlank { friend.userId }, style = MaterialTheme.typography.titleMedium)
                    status?.let { StatusChip(it) }
                    if (FriendsPresentation.playing(friend)) StatusChip(null)
                    if (invited) Text(stringResource(R.string.friends_invited), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelSmall)
                }
                Text(
                    line?.let { stringResource(R.string.friends_listening, it) }
                        ?: stringResource(if (friend.online) R.string.friends_online else R.string.friends_offline),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (FriendsPresentation.showsJoin(friend)) {
                MeloButton(stringResource(R.string.friends_join), onJoin, size = MeloButtonSize.Medium)
            }
        }
    }
}

@Composable
private fun StatusChip(status: FriendStatus?) {
    val label = stringResource(when (status) {
        FriendStatus.Open -> R.string.friends_status_open
        FriendStatus.AskFirst -> R.string.friends_status_ask
        FriendStatus.Private -> R.string.friends_status_private
        null -> R.string.friends_status_playing // music is on, whatever the access
    })
    Text(
        label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSecondaryContainer,
        modifier = Modifier.clip(CircleShape).background(MaterialTheme.colorScheme.secondaryContainer).padding(horizontal = 8.dp, vertical = 2.dp),
    )
}
