/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.search

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.backdrops.LayerBackdrop
import me.kavishdevar.librepods.LibrePodsApplication
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.devices.AirPodsModel
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.presentation.components.primitives.StyledIconButton
import me.kavishdevar.librepods.presentation.components.primitives.StyledInputField
import me.kavishdevar.librepods.presentation.components.primitives.StyledList
import me.kavishdevar.librepods.presentation.components.primitives.StyledListItemOrientation
import me.kavishdevar.librepods.presentation.components.primitives.StyledScaffold
import me.kavishdevar.librepods.presentation.components.primitives.styledListItem
import me.kavishdevar.librepods.presentation.design.DesignSystem
import me.kavishdevar.librepods.presentation.design.LocalDesignSystem
import me.kavishdevar.librepods.presentation.icons.CommonIcons
import me.kavishdevar.librepods.presentation.icons.common.MagnifyingGlass
import me.kavishdevar.librepods.audio.nativeSpatialVersion
import me.kavishdevar.librepods.presentation.screens.apple.supportsNativeSpatialAudio
import me.kavishdevar.librepods.core.devices.supportsStemSwipeScrolling
import me.kavishdevar.librepods.utils.BluetoothIdentitySettings
import me.kavishdevar.librepods.audio.ExperimentalAudioController
import me.kavishdevar.librepods.utils.NativeGameModePolicy
import me.kavishdevar.librepods.utils.XposedState

@Composable
internal fun SettingsSearchRoute(
    device: AppleDevice?,
    navigateBack: (() -> Unit)?,
    onResult: (SettingsSearchResult) -> Unit,
) {
    val appleIdentity = BluetoothIdentitySettings.usesNativeProperties ||
        XposedState.isAvailable && XposedState.bluetoothScopeEnabled
    val entries = device?.let { deviceSearchEntries(searchDevice(it)) }.orEmpty() + appSearchEntries(appleIdentity)
    SettingsSearchContent(entries, navigateBack, onResult)
}

@Composable
private fun searchDevice(device: AppleDevice): SettingsSearchDevice {
    val metadata by device.metadata.collectAsState()
    val state by device.state.collectAsState()
    val settings by device.settings.collectAsState()
    val application = LocalContext.current.applicationContext as? LibrePodsApplication
    val gameMode = application?.nativeGameModeControllers?.get(device.macAddress)?.state?.collectAsState()?.value
    return SettingsSearchDevice(
        address = device.macAddress, metadata = metadata, state = state, settings = settings,
        gameMode = settings.nativeGameModeEnabled || NativeGameModePolicy.supportsReceiver(metadata) &&
            gameMode != null && (gameMode.hostSupported || gameMode.available),
        spatialAudio = supportsNativeSpatialAudio(),
        headTracking = nativeSpatialVersion && metadata.model == AirPodsModel.AIRPODS_PRO_3,
        swipeActions = supportsStemSwipeScrolling(metadata),
        recorder = metadata.firmwareMajor?.let { it >= 8 }
            ?: (metadata.modelNumber in ExperimentalAudioController.MICROPHONE_MODELS),
    )
}

@Composable
internal fun SettingsSearchContent(
    entries: List<SettingsSearchEntry>,
    navigateBack: (() -> Unit)?,
    onResult: (SettingsSearchResult) -> Unit,
) {
    val search = rememberTextFieldState()
    val focus = remember { FocusRequester() }
    // Open the keyboard once, not again when a result is left with Back.
    var focused by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (!focused) {
            focused = true
            focus.requestFocus()
        }
    }
    val resources = LocalResources.current
    val all = remember(entries, resources) {
        entries.map { entry ->
            SettingsSearchResult(entry, resources.getString(entry.title),
                entry.path.joinToString(" › ") { resources.getString(it) },
                entry.description?.let(resources::getString).orEmpty())
        }
    }
    val query = search.text.toString()
    val results = remember(all, query) { searchSettings(all, query) }
    StyledScaffold(title = stringResource(R.string.settings_search), navigateBack = navigateBack) { top, bottom ->
        Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainer).imePadding()
            .padding(horizontal = 16.dp).padding(top = top + 8.dp, bottom = bottom + 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            StyledInputField(search, focus, placeholder = stringResource(R.string.settings_search),
                modifier = Modifier.testTag("settings-search"))
            if (results.isEmpty()) Text(
                stringResource(if (query.isBlank()) R.string.settings_search_hint else R.string.settings_search_no_results),
                modifier = Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            val scroll = rememberScrollState()
            LaunchedEffect(query) { scroll.scrollTo(0) }
            if (results.isNotEmpty()) Column(Modifier.weight(1f).verticalScroll(scroll)) {
                StyledList {
                    results.forEachIndexed { index, result ->
                        styledListItem(contentText = result.title, supportingText = result.path,
                            onClick = { onResult(result) }, orientation = StyledListItemOrientation.Vertical,
                            modifier = Modifier.testTag("settings-search-result-$index"))
                    }
                }
            }
        }
    }
}

/** The header buttons of a settings page: the magnifier, where there is a search to open. */
internal fun settingsSearchActions(onClick: (() -> Unit)?): List<@Composable (LayerBackdrop?) -> Unit> =
    if (onClick == null) emptyList() else listOf({ backdrop -> SettingsSearchButton(backdrop, onClick) })

@Composable
private fun SettingsSearchButton(backdrop: LayerBackdrop?, onClick: () -> Unit) {
    val description = stringResource(R.string.settings_search)
    if (LocalDesignSystem.current == DesignSystem.Material) {
        FilledTonalIconButton(onClick = onClick, modifier = Modifier.testTag("settings-search-button")
            .minimumInteractiveComponentSize()
            .size(IconButtonDefaults.mediumContainerSize(IconButtonDefaults.IconButtonWidthOption.Uniform))) {
            Icon(CommonIcons.MagnifyingGlass, description, Modifier.size(IconButtonDefaults.mediumIconSize))
        }
    } else StyledIconButton(onClick = onClick, backdrop = backdrop, modifier = Modifier.testTag("settings-search-button")) {
        Icon(CommonIcons.MagnifyingGlass, description, Modifier.size(22.dp),
            tint = MaterialTheme.colorScheme.onBackground)
    }
}
