/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.presentation.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import `in`.melo.MeloModel
import `in`.melo.R
import `in`.melo.data.rooms.RoomIdentity
import `in`.melo.presentation.components.HomeGradientTopBar
import `in`.melo.presentation.components.MeloButton
import `in`.melo.presentation.components.MeloButtonSize
import `in`.melo.presentation.components.MeloButtonStyle
import `in`.melo.presentation.components.MeloTextField
import `in`.melo.presentation.components.MiniPlayerHeight
import `in`.melo.presentation.navigation.Screen
import `in`.melo.presentation.navigation.navigateSafely
import `in`.melo.ui.glass.MeloAlertDialog
import `in`.melo.ui.theme.MeloLayout

/** The Listen tab: Rooms and Friends, for listening together. */
@Composable
fun ListenScreen(model: MeloModel, navController: NavHostController, paddingValues: PaddingValues) {
    val context = LocalContext.current
    val ui = model.ui
    val youtubeAccount by model.youTubeAccount.collectAsStateWithLifecycle()
    val spotifyProfile by model.spotifyAccountProfile.collectAsStateWithLifecycle()
    val discovery by model.discovery.collectAsStateWithLifecycle()
    val hasSong by remember(ui) { ui.derivedHasSong }.collectAsStateWithLifecycle()
    var section by rememberSaveable { mutableIntStateOf(0) }

    // The display name is asked for once, just before the first thing that needs it.
    var afterName by remember { mutableStateOf<(() -> Unit)?>(null) }
    val ensureName: (() -> Unit) -> Unit = { proceed ->
        if (RoomIdentity.needsPrompt(context)) afterName = proceed else proceed()
    }

    // Refusals of bot commands: the server's own words, else ours, shown in the app's one snackbar host.
    androidx.compose.runtime.LaunchedEffect(Unit) {
        `in`.melo.data.rooms.RoomSessionHost.botFailures.collect { failure ->
            val text = failure.serverMessage ?: context.getString(
                when (failure.kind) {
                    `in`.melo.data.rooms.BotFailure.Kind.NoBot -> R.string.bot_err_no_bot
                    `in`.melo.data.rooms.BotFailure.Kind.NotHost -> R.string.bot_err_not_host
                    `in`.melo.data.rooms.BotFailure.Kind.Rejected -> R.string.bot_err_rejected
                },
            )
            runCatching { model.showMessage(text) }
        }
    }

    // A track the server refused: its words, once.
    androidx.compose.runtime.LaunchedEffect(Unit) {
        `in`.melo.data.rooms.RoomSessionHost.trackRejections.collect { message ->
            runCatching { model.showMessage(context.getString(R.string.rooms_banner_error, message)) }
        }
    }

    val topBarScroll = `in`.melo.presentation.components.rememberScrolledUnder()
    Scaffold(
        modifier = Modifier.fillMaxSize().nestedScroll(topBarScroll.connection),
        containerColor = `in`.melo.presentation.components.pageBackground(),
        topBar = {
            Box(Modifier.offset { androidx.compose.ui.unit.IntOffset(0, topBarScroll.offsetPx.toInt()) }) {
                HomeGradientTopBar(
                    onSettingsClick = { navController.navigateSafely(Screen.Settings.route) },
                    onHistoryClick = { navController.navigateSafely(Screen.History.route) },
                    profileImageUrl = youtubeAccount?.photoUrl,
                    spotifyConnected = discovery.spotifyEnabled,
                    spotifyProfile = spotifyProfile,
                    onProfileClick = { navController.navigateSafely(Screen.SettingsCategory.createRoute("account")) },
                    transparentContainer = true,
                    settingsButtonDirect = true,
                    title = stringResource(R.string.nav_bar_listen),
                )
            }
            `in`.melo.presentation.components.StatusBarFade { topBarScroll.fraction }
        },
    ) { inner ->
        Column(
            Modifier
                .fillMaxSize()
                .background(`in`.melo.presentation.components.pageBackground())
                .verticalScroll(rememberScrollState())
                .padding(
                    start = MeloLayout.PageGutter, end = MeloLayout.PageGutter,
                    top = inner.calculateTopPadding() + 12.dp,
                    bottom = paddingValues.calculateBottomPadding() + 38.dp + if (hasSong) MiniPlayerHeight else 0.dp,
                ),
            verticalArrangement = Arrangement.spacedBy(MeloLayout.Space6),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                MeloButton(stringResource(R.string.listen_tab_rooms), { section = 0 }, Modifier.weight(1f), size = MeloButtonSize.Medium,
                    style = if (section == 0) MeloButtonStyle.Primary else MeloButtonStyle.Tonal)
                MeloButton(stringResource(R.string.friends_title), { section = 1 }, Modifier.weight(1f), size = MeloButtonSize.Medium,
                    style = if (section == 1) MeloButtonStyle.Primary else MeloButtonStyle.Tonal)
            }
            if (section == 0) RoomsContent(ensureName)
            else FriendsContent(ensureName, onJoined = { section = 0 })
        }
    }

    afterName?.let { proceed ->
        var typed by remember { mutableStateOf("") }
        MeloAlertDialog(
            onDismissRequest = { afterName = null },
            title = { Text(stringResource(R.string.listen_name_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.listen_name_text))
                    MeloTextField(typed, { typed = it }, Modifier.fillMaxWidth(), singleLine = true,
                        placeholder = { Text(stringResource(R.string.listen_name_hint)) })
                }
            },
            confirmButton = {
                MeloButton(stringResource(R.string.listen_name_confirm), {
                    if (RoomIdentity.save(context, typed)) { afterName = null; proceed() }
                }, enabled = typed.isNotBlank(), size = MeloButtonSize.Medium)
            },
            dismissButton = {
                MeloButton(stringResource(R.string.common_cancel), { afterName = null }, size = MeloButtonSize.Medium, style = MeloButtonStyle.Text)
            },
        )
    }
}
