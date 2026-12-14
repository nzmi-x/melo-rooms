/*
 * Copyright (C) 2026 Melo Project
 *
 * Licensed under the GNU General Public License, version 3 or later.
 * You may obtain a copy of the License at
 *
 *      https://www.gnu.org/licenses/gpl-3.0.html
 */
package `in`.melo.presentation.screens

import `in`.melo.presentation.components.MeloSpinner
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.zIndex
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import `in`.melo.MeloModel
import `in`.melo.R
import `in`.melo.data.addons.AddonConfig
import `in`.melo.data.addons.AddonException
import `in`.melo.data.addons.AddonProblem
import `in`.melo.data.addons.AddonStore
import `in`.melo.data.jiosaavn.JioSaavn
import `in`.melo.data.muzo.Muzo
import `in`.melo.data.muzo.MuzoKeyCheck
import `in`.melo.presentation.components.MeloButton
import `in`.melo.presentation.components.MeloButtonSize
import `in`.melo.presentation.components.MeloButtonStyle
import `in`.melo.presentation.components.MeloCard
import `in`.melo.presentation.icons.MeloIcons
import `in`.melo.ui.glass.MeloAlertDialog
import `in`.melo.ui.glass.MeloSwitch
import `in`.melo.ui.theme.MeloLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import `in`.melo.presentation.components.MeloTextField

/**
 * Add-ons: other people's catalogues Melo can search and play from, in the
 * listener's order of preference, and whether queued tracks prefer them.
 */
@Composable
internal fun AddonsSettings(model: MeloModel, navController: NavHostController) {
    val context = LocalContext.current
    val resources = androidx.compose.ui.platform.LocalResources.current
    val store = remember { AddonStore.get(context) }
    val addons by store.addons.collectAsStateWithLifecycle()
    val settings by model.ui.settings.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var adding by remember { mutableStateOf(false) }
    var managing by remember { mutableStateOf<String?>(null) }
    var pickingQuality by remember { mutableStateOf<String?>(null) }
    var removing by remember { mutableStateOf<AddonConfig?>(null) }
    /** What the last check of each add-on found, until the page is left. */
    val checks = remember { mutableStateMapOf<String, String>() }
    remember { Muzo.init(context) }
    val muzo by Muzo.settings.collectAsStateWithLifecycle()
    var managingMuzo by remember { mutableStateOf(false) }
    var pickingMuzoQuality by remember { mutableStateOf(false) }
    var editingMuzoKey by remember { mutableStateOf(false) }
    var removingMuzoKey by remember { mutableStateOf(false) }
    val anyEnabled = addons.any { it.enabled } || settings.jioSaavn || muzo.active

    /** Direct Source Stream needs a source to ask; switched off once none is left. */
    fun dropDirectStreamIfNone() {
        if (store.enabled().isEmpty() && !Muzo.settings.value.active && !model.ui.settings.value.jioSaavn) {
            model.ui.updateSettings { it.copy(directSourceStream = false) }
        }
    }

    fun checkMuzo() {
        checks[Muzo.ID] = resources.getString(R.string.addons_checking)
        scope.launch {
            checks[Muzo.ID] = muzoCheckText(resources, Muzo.check(Muzo.settings.value.apiKey))
        }
    }

    fun check(config: AddonConfig) {
        checks[config.id] = resources.getString(R.string.addons_checking)
        scope.launch {
            val result = withContext(Dispatchers.IO) { store.identify(config.url) }
            result.onSuccess { store.refresh(config.id, it) }
            checks[config.id] = result.fold(
                { resources.getString(R.string.addons_check_ok) },
                { resources.getString(addonProblemText(it)) },
            )
        }
    }

    SettingsScaffold(stringResource(R.string.settings_addons_title), navController) {
        SettingsSection(title = null, footer = stringResource(R.string.addons_direct_stream_footer)) {
            SwitchSettingItem(
                title = stringResource(R.string.addons_direct_stream),
                subtitle = if (anyEnabled) stringResource(R.string.addons_direct_stream_subtitle)
                    else stringResource(R.string.addons_add_one_first),
                checked = settings.directSourceStream && anyEnabled,
                onCheckedChange = { on -> model.ui.updateSettings { it.copy(directSourceStream = on) } },
                leadingIcon = { Icon(MeloIcons.Quality, null, tint = MaterialTheme.colorScheme.onSurface) },
                enabled = anyEnabled,
            )
            SwitchSettingItem(
                title = stringResource(R.string.addons_lossless_upgrade),
                subtitle = if (anyEnabled) stringResource(R.string.addons_lossless_upgrade_subtitle)
                    else stringResource(R.string.addons_add_one_first),
                checked = settings.losslessUpgrade && anyEnabled,
                onCheckedChange = { on -> model.ui.updateSettings { it.copy(losslessUpgrade = on) } },
                leadingIcon = { Icon(MeloIcons.GraphicEq, null, tint = MaterialTheme.colorScheme.onSurface) },
                enabled = anyEnabled,
            )
            if ((settings.directSourceStream || settings.losslessUpgrade) && anyEnabled) {
                SliderSettingsItem(
                    label = stringResource(R.string.addons_tolerance),
                    value = settings.addonLengthToleranceSec.toFloat(),
                    valueRange = 1f..15f,
                    steps = 13,
                    onValueChange = { v -> model.ui.updateSettings { it.copy(addonLengthToleranceSec = v.toInt().coerceIn(1, 15)) } },
                    valueText = { resources.getString(R.string.addons_tolerance_value, it.toInt()) },
                )
            }
        }

        SettingsSection(title = stringResource(R.string.addons_section), footer = stringResource(R.string.addons_footer)) {
            val reorderable = addons.size > 1 && LocalSettingsFilter.current == null
            ReorderableAddons(addons, enabled = reorderable, onReorder = { order -> store.reorder(order.map(AddonConfig::id)) }) { position, config, rowModifier, handle ->
                val quality = config.qualityOptions.firstOrNull { it.value == config.pickedQuality }?.label
                    ?: config.qualityOptions.firstOrNull()?.label
                val subtitle = checks[config.id] ?: listOfNotNull(
                    if (`in`.melo.data.addons.AddonPresets.isOrigin(config)) stringResource(R.string.addons_origin_note) else null,
                    config.version.ifBlank { null }?.let { stringResource(R.string.addons_version, it) },
                    quality,
                    if (config.needsLosslessOutput) stringResource(R.string.addons_needs_lossless_output) else null,
                    if (!config.allowDownloads) stringResource(R.string.addons_no_downloads) else null,
                ).joinToString(" · ")
                if (settingsShown(config.name, subtitle)) MeloCard(modifier = rowModifier, onClick = { managing = config.id }) {
                    SettingsRow(
                        title = config.name,
                        subtitle = subtitle,
                        leadingIcon = { AddonPosition(position) },
                        enabled = config.enabled,
                    ) {
                        MeloSwitch(checked = config.enabled, onCheckedChange = { on -> store.setEnabled(config.id, on) })
                        handle()
                    }
                }
            }
            val muzoSubtitle = checks[Muzo.ID] ?: if (muzo.hasKey) muzoQuality(muzo.pickedQuality) else stringResource(R.string.addons_muzo_subtitle)
            if (settingsShown(Muzo.NAME, muzoSubtitle)) MeloCard(
                modifier = Modifier.fillMaxWidth(),
                onClick = { if (muzo.hasKey) managingMuzo = true else editingMuzoKey = true },
            ) {
                SettingsRow(
                    title = Muzo.NAME,
                    subtitle = muzoSubtitle,
                    leadingIcon = { AddonPosition(addons.size + 1) },
                    enabled = muzo.active,
                ) {
                    MeloSwitch(checked = muzo.active, onCheckedChange = { on ->
                        if (on && !muzo.hasKey) {
                            editingMuzoKey = true
                        } else {
                            Muzo.setEnabled(on)
                            if (!on) dropDirectStreamIfNone()
                        }
                    })
                }
            }
            if (settingsShown(JioSaavn.NAME, stringResource(R.string.addons_jiosaavn_subtitle))) MeloCard(modifier = Modifier.fillMaxWidth()) {
                SettingsRow(
                    title = JioSaavn.NAME,
                    subtitle = stringResource(R.string.addons_jiosaavn_subtitle),
                    leadingIcon = { AddonPosition(addons.size + 2) },
                    enabled = settings.jioSaavn,
                ) {
                    MeloSwitch(checked = settings.jioSaavn, onCheckedChange = { on ->
                        model.ui.updateSettings {
                            it.copy(jioSaavn = on, directSourceStream = it.directSourceStream && (on || store.enabled().isNotEmpty() || Muzo.settings.value.active))
                        }
                    })
                }
            }
            SettingsItem(
                title = stringResource(R.string.addons_add),
                subtitle = stringResource(R.string.addons_add_subtitle),
                leadingIcon = { Icon(MeloIcons.Add, null, tint = MaterialTheme.colorScheme.primary) },
                onClick = { adding = true },
            )
        }

        WarmSettingsSection()
    }

    if (adding) AddAddonDialog(store, onDismiss = { adding = false }, onAdded = { config ->
        adding = false
        Toast.makeText(context, resources.getString(R.string.addons_added, config.name), Toast.LENGTH_SHORT).show()
    })

    val managed = addons.firstOrNull { it.id == managing }
    if (managed != null) {
        val index = addons.indexOf(managed)
        val actions = linkedMapOf<String, String>().apply {
            if (managed.qualityOptions.isNotEmpty()) put("quality", stringResource(R.string.addons_quality))
            put("check", stringResource(R.string.addons_check))
            if (index > 0) put("up", stringResource(R.string.addons_move_up))
            if (index < addons.lastIndex) put("down", stringResource(R.string.addons_move_down))
            put("remove", stringResource(R.string.addons_remove))
        }
        val currentQuality = managed.qualityOptions.firstOrNull { it.value == managed.pickedQuality }
            ?: managed.qualityOptions.firstOrNull()
        SettingsOptionsSheet(
            title = managed.name,
            options = actions,
            selectedKey = "",
            details = buildMap { currentQuality?.let { put("quality", it.label) } },
            onSelect = { key ->
                managing = null
                when (key) {
                    "quality" -> pickingQuality = managed.id
                    "check" -> check(managed)
                    "up" -> store.move(managed.id, -1)
                    "down" -> store.move(managed.id, 1)
                    "remove" -> removing = managed
                }
            },
            onDismiss = { managing = null },
        )
    }

    val picking = addons.firstOrNull { it.id == pickingQuality }
    if (picking != null) {
        SettingsOptionsSheet(
            title = stringResource(R.string.addons_quality),
            options = picking.qualityOptions.associate { it.value to it.label },
            selectedKey = picking.pickedQuality ?: picking.qualityOptions.firstOrNull()?.value.orEmpty(),
            note = stringResource(R.string.addons_quality_note),
            onSelect = { value -> store.setQuality(picking.id, value); pickingQuality = null },
            onDismiss = { pickingQuality = null },
        )
    }

    removing?.let { config ->
        SettingsConfirmDialog(
            title = stringResource(R.string.addons_remove_title, config.name),
            text = stringResource(R.string.addons_remove_message),
            confirm = stringResource(R.string.addons_remove),
            onConfirm = {
                store.remove(config.id)
                dropDirectStreamIfNone()
            },
            onDismiss = { removing = null },
        )
    }

    if (managingMuzo) {
        SettingsOptionsSheet(
            title = Muzo.NAME,
            options = linkedMapOf(
                "quality" to stringResource(R.string.addons_quality),
                "check" to stringResource(R.string.addons_check),
                "key" to stringResource(R.string.addons_muzo_change_key),
                "remove" to stringResource(R.string.addons_muzo_remove_key),
            ),
            selectedKey = "",
            details = mapOf("quality" to muzoQuality(muzo.pickedQuality)),
            onSelect = { key ->
                managingMuzo = false
                when (key) {
                    "quality" -> pickingMuzoQuality = true
                    "check" -> checkMuzo()
                    "key" -> editingMuzoKey = true
                    "remove" -> removingMuzoKey = true
                }
            },
            onDismiss = { managingMuzo = false },
        )
    }

    if (pickingMuzoQuality) {
        SettingsOptionsSheet(
            title = stringResource(R.string.addons_quality),
            options = Muzo.QUALITY_OPTIONS.associate { it.value to it.label },
            selectedKey = muzo.pickedQuality ?: Muzo.QUALITY_OPTIONS.first().value,
            note = stringResource(R.string.addons_quality_note),
            onSelect = { value -> Muzo.setQuality(value); pickingMuzoQuality = false },
            onDismiss = { pickingMuzoQuality = false },
        )
    }

    if (editingMuzoKey) MuzoKeyDialog(onDismiss = { editingMuzoKey = false }, onSaved = { check ->
        editingMuzoKey = false
        checks[Muzo.ID] = muzoCheckText(resources, check)
    })

    if (removingMuzoKey) {
        SettingsConfirmDialog(
            title = stringResource(R.string.addons_muzo_remove_key),
            text = stringResource(R.string.addons_muzo_remove_key_message),
            confirm = stringResource(R.string.addons_remove),
            onConfirm = {
                Muzo.removeKey()
                checks.remove(Muzo.ID)
                dropDirectStreamIfNone()
            },
            onDismiss = { removingMuzoKey = false },
        )
    }
}

/** The label of the Muzo quality picked, or of its default. */
private fun muzoQuality(picked: String?): String =
    (Muzo.QUALITY_OPTIONS.firstOrNull { it.value == picked } ?: Muzo.QUALITY_OPTIONS.first()).label

private fun muzoCheckText(resources: android.content.res.Resources, check: MuzoKeyCheck): String = when (check) {
    is MuzoKeyCheck.Works -> if (check.remaining != null && check.limit != null) {
        resources.getString(R.string.addons_muzo_quota, check.remaining, check.limit)
    } else {
        resources.getString(R.string.addons_check_ok)
    }
    MuzoKeyCheck.Rejected -> resources.getString(R.string.addons_muzo_key_rejected)
    MuzoKeyCheck.Unreachable -> resources.getString(R.string.addon_problem_unreachable)
}

/**
 * The listener's Muzo Data API key. Melo builds the add-on address from it; a key the
 * server turns down is not kept, while one that could not be checked is.
 */
@Composable
private fun MuzoKeyDialog(onDismiss: () -> Unit, onSaved: (MuzoKeyCheck) -> Unit) {
    val resources = androidx.compose.ui.platform.LocalResources.current
    val uriHandler = LocalUriHandler.current
    val scope = rememberCoroutineScope()
    var key by remember { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    fun submit() {
        val entered = key.trim()
        if (entered.isEmpty() || working) return
        if (!Muzo.isValidKey(entered)) { error = resources.getString(R.string.addons_muzo_key_invalid); return }
        working = true
        error = null
        scope.launch {
            val check = Muzo.check(entered)
            working = false
            if (check == MuzoKeyCheck.Rejected) {
                error = resources.getString(R.string.addons_muzo_key_rejected)
            } else {
                Muzo.setKey(entered)
                onSaved(check)
            }
        }
    }

    MeloAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.addons_muzo_key_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(MeloLayout.Space3)) {
                Text(stringResource(R.string.addons_muzo_key_message), style = MaterialTheme.typography.bodyMedium)
                MeloTextField(
                    value = key,
                    onValueChange = { key = it; error = null },
                    placeholder = { Text("muzo_live_…") },
                    singleLine = true,
                    enabled = !working,
                    isError = error != null,
                    supportingText = error?.let { { Text(it) } },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                    trailingIcon = if (working) ({ MeloSpinner(Modifier.size(18.dp)) }) else null,
                    modifier = Modifier.fillMaxWidth(),
                )
                MeloButton(
                    text = stringResource(R.string.addons_muzo_get_key),
                    onClick = { runCatching { uriHandler.openUri(Muzo.CONSOLE_URL) } },
                    size = MeloButtonSize.Medium, style = MeloButtonStyle.Text,
                )
            }
        },
        confirmButton = {
            MeloButton(
                text = stringResource(R.string.common_save), onClick = ::submit,
                enabled = key.isNotBlank() && !working, size = MeloButtonSize.Medium,
            )
        },
        dismissButton = {
            MeloButton(
                text = stringResource(R.string.common_cancel), onClick = onDismiss,
                size = MeloButtonSize.Medium, style = MeloButtonStyle.Text,
            )
        },
    )
}

/** The place an add-on takes in the order search and playback ask them in. */
@Composable
private fun AddonPosition(position: Int) {
    Text(
        text = "$position",
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurface,
    )
}

/**
 * The add-on rows, dragged by their handles to set which is asked first.
 *
 * The gesture keeps only how far the finger has travelled and the slot it began
 * on; where the row is drawn and which slot it holds both follow from those, so
 * they cannot drift apart however many swaps happen. Row heights are frozen for
 * the gesture, so a relayout mid-drag cannot move the boundaries being measured
 * against. The order is saved once, when the finger lifts.
 */
@Composable
private fun ReorderableAddons(
    addons: List<AddonConfig>,
    enabled: Boolean,
    onReorder: (List<AddonConfig>) -> Unit,
    row: @Composable (position: Int, config: AddonConfig, modifier: Modifier, handle: @Composable () -> Unit) -> Unit,
) {
    var liveOrder by remember(addons) { mutableStateOf(addons) }
    var dragged by remember { mutableStateOf<String?>(null) }
    var totalDrag by remember { mutableFloatStateOf(0f) }
    var startIndex by remember { mutableIntStateOf(0) }
    /** How far the dragged row's slot has moved: the heights of the rows it has passed. */
    var slotShift by remember { mutableFloatStateOf(0f) }
    val heights = remember { mutableStateMapOf<String, Float>() }
    var lockedHeights by remember { mutableStateOf<Map<String, Float>>(emptyMap()) }
    val haptics = LocalHapticFeedback.current
    val lifted = MaterialTheme.colorScheme.surfaceContainerHigh
    val dragLabel = stringResource(R.string.addons_drag)
    val currentAddons by rememberUpdatedState(addons)
    val currentOnReorder by rememberUpdatedState(onReorder)

    fun settle() { dragged = null; totalDrag = 0f; slotShift = 0f }

    liveOrder.forEachIndexed { index, config ->
        key(config.id) {
            val isDragging = config.id == dragged
            val modifier = Modifier
                .fillMaxWidth()
                .zIndex(if (isDragging) 1f else 0f)
                .onSizeChanged { heights[config.id] = it.height.toFloat() }
                .graphicsLayer { translationY = if (dragged == config.id) totalDrag - slotShift else 0f }
                .then(if (isDragging) Modifier.background(lifted, MeloLayout.CardShape) else Modifier)
            val handle: @Composable () -> Unit = {
                if (enabled) Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(40.dp)
                        .semantics { contentDescription = dragLabel }
                        .pointerInput(Unit) {
                            detectDragGestures(
                                onDragStart = {
                                    dragged = config.id
                                    totalDrag = 0f
                                    slotShift = 0f
                                    startIndex = liveOrder.indexOfFirst { it.id == config.id }
                                    lockedHeights = heights.toMap()
                                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                },
                                onDrag = { change, delta ->
                                    change.consume()
                                    val height = { id: String -> lockedHeights[id] ?: 0f }
                                    var at = liveOrder.indexOfFirst { it.id == config.id }
                                    if (at < 0 || lockedHeights.isEmpty()) return@detectDragGestures
                                    // Held past either end, the row stops there under the finger.
                                    val others = liveOrder.filterNot { it.id == config.id }
                                    totalDrag = (totalDrag + delta.y).coerceIn(
                                        -others.take(startIndex).sumOf { height(it.id).toDouble() }.toFloat(),
                                        others.drop(startIndex).sumOf { height(it.id).toDouble() }.toFloat(),
                                    )
                                    // A quick finger can pass several rows in one event.
                                    while (true) {
                                        val offset = totalDrag - slotShift
                                        val below = liveOrder.getOrNull(at + 1)?.let { height(it.id) }
                                        val above = liveOrder.getOrNull(at - 1)?.let { height(it.id) }
                                        if (below != null && below > 0f && offset > below * SWAP_THRESHOLD) {
                                            liveOrder = liveOrder.toMutableList().apply { add(at + 1, removeAt(at)) }
                                            slotShift += below
                                            at++
                                        } else if (above != null && above > 0f && offset < -above * SWAP_THRESHOLD) {
                                            liveOrder = liveOrder.toMutableList().apply { add(at - 1, removeAt(at)) }
                                            slotShift -= above
                                            at--
                                        } else {
                                            break
                                        }
                                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    }
                                },
                                onDragEnd = {
                                    settle()
                                    if (liveOrder.map { it.id } != currentAddons.map { it.id }) currentOnReorder(liveOrder)
                                },
                                onDragCancel = {
                                    settle()
                                    liveOrder = currentAddons
                                },
                            )
                        },
                ) {
                    Icon(MeloIcons.DragHandle, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
                }
            }
            row(index + 1, config, modifier, handle)
        }
    }
}

/**
 * How far past a neighbour a row is carried before the two trade places, as a
 * share of the neighbour's height. Above half, so a row that has just swapped
 * does not sit on the line of swapping straight back.
 */
private const val SWAP_THRESHOLD = 0.6f

/** Paste an address; the add-on is asked what it is before it joins the list. */
@Composable
private fun AddAddonDialog(store: AddonStore, onDismiss: () -> Unit, onAdded: (AddonConfig) -> Unit) {
    val context = LocalContext.current
    val resources = androidx.compose.ui.platform.LocalResources.current
    val scope = rememberCoroutineScope()
    var url by remember { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    fun submit() {
        val entered = url.trim()
        if (entered.isEmpty() || working) return
        if (store.hasUrl(entered)) { error = resources.getString(R.string.addons_duplicate); return }
        working = true
        error = null
        scope.launch {
            val result = withContext(Dispatchers.IO) { store.identify(entered) }
            working = false
            result.onSuccess { manifest -> onAdded(store.add(entered, manifest)) }
                .onFailure { error = resources.getString(addonProblemText(it)) }
        }
    }

    MeloAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.addons_add)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(MeloLayout.Space3)) {
                Text(stringResource(R.string.addons_add_message), style = MaterialTheme.typography.bodyMedium)
                MeloTextField(
                    value = url,
                    onValueChange = { url = it; error = null },
                    placeholder = { Text(stringResource(R.string.addons_add_placeholder)) },
                    singleLine = true,
                    enabled = !working,
                    isError = error != null,
                    supportingText = error?.let { { Text(it) } },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false),
                    trailingIcon = if (working) ({ MeloSpinner(Modifier.size(18.dp)) }) else null,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            MeloButton(
                text = stringResource(R.string.addons_add_confirm), onClick = ::submit,
                enabled = url.isNotBlank() && !working, size = MeloButtonSize.Medium,
            )
        },
        dismissButton = {
            MeloButton(
                text = stringResource(R.string.common_cancel), onClick = onDismiss,
                size = MeloButtonSize.Medium, style = MeloButtonStyle.Text,
            )
        },
    )
}

private fun addonProblemText(failure: Throwable): Int = when ((failure as? AddonException)?.problem) {
    AddonProblem.NotAnAddon -> R.string.addon_problem_not_an_addon
    AddonProblem.NoSearch -> R.string.addon_problem_no_search
    AddonProblem.NoManifest -> R.string.addon_problem_no_manifest
    AddonProblem.BadAddress -> R.string.addon_problem_bad_address
    AddonProblem.EmptyAnswer -> R.string.addon_problem_empty
    AddonProblem.NeedsAttestation -> R.string.addon_problem_attestation
    AddonProblem.Refused -> R.string.addon_problem_refused
    null -> R.string.addon_problem_unreachable
}
