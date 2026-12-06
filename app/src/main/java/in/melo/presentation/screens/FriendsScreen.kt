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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import `in`.melo.MeloModel
import `in`.melo.R
import `in`.melo.data.friends.Friend
import `in`.melo.data.friends.FriendPolicy
import `in`.melo.data.friends.FriendsHost
import `in`.melo.data.friends.FriendsPresentation
import `in`.melo.data.friends.JoinState
import `in`.melo.data.rooms.RoomPrefs
import `in`.melo.data.rooms.RoomSessionHost
import `in`.melo.presentation.components.MeloButton
import `in`.melo.presentation.components.MeloButtonSize
import `in`.melo.presentation.components.MeloButtonStyle
import `in`.melo.presentation.components.MeloCard
import `in`.melo.presentation.components.MeloTextField
import `in`.melo.presentation.navigation.Screen
import `in`.melo.presentation.navigation.navigateSafely
import `in`.melo.ui.glass.MeloAlertDialog
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The Friends half of the Listen tab: who is around, what they are listening to, and whether they
 * may walk into your room. [ensureName] runs its action once the listener has a display name;
 * [onJoined] runs when a friend's room has let this phone in.
 */
@Composable
fun ColumnScope.FriendsContent(ensureName: (proceed: () -> Unit) -> Unit, onJoined: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val wired = remember { FriendsHost.get(context) }
    val repo = wired.repository
    val ui by repo.state.collectAsStateWithLifecycle()
    val join by wired.join.state.collectAsStateWithLifecycle()
    var adding by remember { mutableStateOf(false) }
    var inviting by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf<Friend?>(null) }

    // Friends need an identity, which needs a name: nothing is asked of the server before there is one.
    val name = `in`.melo.data.rooms.RoomIdentity.current(context)
    LaunchedEffect(name) { if (name != null) while (true) { repo.refresh(); delay(15_000) } }

    val notAllowed = stringResource(R.string.friends_not_allowed)
    val timedOut = stringResource(R.string.friends_join_timed_out)
    val failed = stringResource(R.string.friends_join_failed)
    LaunchedEffect(join) {
        when (val s = join) {
            is JoinState.Admitted -> {
                RoomSessionHost.join(context, s.roomCode)
                wired.join.dismiss()
                onJoined()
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
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
        MeloButton(stringResource(R.string.friends_add), { ensureName { repo.clearInvite(); adding = true } },
            Modifier.weight(1f), size = MeloButtonSize.Medium)
        MeloButton(stringResource(R.string.friends_invite), { ensureName { inviting = true; scope.launch { repo.createInvite() } } },
            Modifier.weight(1f), size = MeloButtonSize.Medium, style = MeloButtonStyle.Tonal)
    }
    if (ui.error) Text(
        stringResource(R.string.friends_error_detail, ui.errorDetail ?: stringResource(R.string.friends_error)),
        color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall,
    )
    if (ui.loaded && ui.friends.isEmpty() && !ui.error) {
        Text(stringResource(R.string.friends_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    ui.friends.forEach { friend ->
        FriendRow(
            friend,
            onJoin = { friend.listening?.let { listening -> ensureName { wired.join.join(listening.roomCode) } } },
            onPolicy = { policy -> scope.launch { repo.setPolicy(friend.userId, policy) } },
            onRemove = { removing = friend },
        )
    }

    if (adding) {
        var code by remember { mutableStateOf("") }
        MeloAlertDialog(
            onDismissRequest = { adding = false },
            title = { Text(stringResource(R.string.friends_add)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    MeloTextField(code, { code = it.trim().uppercase() }, Modifier.fillMaxWidth(),
                        placeholder = { Text(stringResource(R.string.friends_add_hint)) })
                    if (ui.addFailed) Text(ui.addError ?: stringResource(R.string.friends_add_failed), color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                MeloButton(stringResource(R.string.friends_add_confirm), {
                    scope.launch { if (repo.accept(code)) adding = false }
                }, enabled = code.isNotBlank(), size = MeloButtonSize.Medium)
            },
            dismissButton = {
                MeloButton(stringResource(R.string.common_cancel), { adding = false }, size = MeloButtonSize.Medium, style = MeloButtonStyle.Text)
            },
        )
    }

    if (inviting) {
        val clipboard = LocalClipboardManager.current
        val copied = stringResource(R.string.friends_copied)
        MeloAlertDialog(
            onDismissRequest = { inviting = false; repo.clearInvite() },
            title = { Text(stringResource(R.string.friends_invite)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.friends_invite_code_label), style = MaterialTheme.typography.bodySmall)
                    Text(
                        ui.inviteCode ?: if (ui.inviteFailed) ui.inviteError ?: stringResource(R.string.friends_invite_failed) else "…",
                        style = MaterialTheme.typography.headlineSmall,
                    )
                }
            },
            confirmButton = {
                MeloButton(stringResource(R.string.friends_copy), {
                    ui.inviteCode?.let { clipboard.setText(AnnotatedString(it)); Toast.makeText(context, copied, Toast.LENGTH_SHORT).show() }
                }, enabled = ui.inviteCode != null, size = MeloButtonSize.Medium)
            },
            dismissButton = {
                MeloButton(stringResource(R.string.common_cancel), { inviting = false; repo.clearInvite() }, size = MeloButtonSize.Medium, style = MeloButtonStyle.Text)
            },
        )
    }

    removing?.let { friend ->
        SettingsConfirmDialog(
            title = stringResource(R.string.friends_remove_title, friend.name),
            text = stringResource(R.string.friends_remove_text),
            confirm = stringResource(R.string.friends_remove),
            onConfirm = { scope.launch { repo.remove(friend.userId) } },
            onDismiss = { removing = null },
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

@Composable
private fun FriendRow(friend: Friend, onJoin: () -> Unit, onPolicy: (FriendPolicy) -> Unit, onRemove: () -> Unit) {
    val line = FriendsPresentation.listeningLine(friend.listening)
    MeloCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(
                    Modifier.size(10.dp).clip(CircleShape)
                        .background(if (friend.online) Color(0xFF34C759) else MaterialTheme.colorScheme.outline)
                )
                Column(Modifier.weight(1f)) {
                    Text(friend.name.ifBlank { friend.userId }, style = MaterialTheme.typography.titleMedium)
                    Text(
                        line?.let { stringResource(R.string.friends_listening, it) }
                            ?: stringResource(if (friend.online) R.string.friends_online else R.string.friends_offline),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (FriendsPresentation.canJoin(friend)) {
                    MeloButton(stringResource(R.string.friends_join), onJoin, size = MeloButtonSize.Medium)
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(
                    FriendPolicy.Always to R.string.friends_policy_always,
                    FriendPolicy.Ask to R.string.friends_policy_ask,
                    FriendPolicy.Never to R.string.friends_policy_off,
                ).forEach { (policy, label) ->
                    MeloButton(
                        stringResource(label), { onPolicy(policy) }, Modifier.weight(1f), size = MeloButtonSize.Medium,
                        style = if (friend.joinPolicy == policy) MeloButtonStyle.Primary else MeloButtonStyle.Outlined,
                    )
                }
            }
            MeloButton(stringResource(R.string.friends_remove), onRemove, size = MeloButtonSize.Medium, style = MeloButtonStyle.Text)
        }
    }
}
