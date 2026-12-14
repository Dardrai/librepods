package me.kavishdevar.librepods.presentation.screens.apple

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.devices.AirPodsSpecs
import me.kavishdevar.librepods.core.devices.BaseCapability
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.core.devices.effectiveControl
import me.kavishdevar.librepods.presentation.components.primitives.StyledList
import me.kavishdevar.librepods.presentation.components.primitives.StyledScaffold
import me.kavishdevar.librepods.presentation.components.primitives.StyledToggle
import me.kavishdevar.librepods.presentation.components.primitives.styledListItem
import me.kavishdevar.librepods.presentation.viewmodel.AppleUiState
import me.kavishdevar.librepods.presentation.viewmodel.AppleViewModel

@Composable
fun StemGestureSettingsScreen(viewModel: AppleViewModel, navigateBack: (() -> Unit)?) {
    val ui by viewModel.uiState.collectAsState()
    val connection by viewModel.connectionState.collectAsState()
    val connected = connection == ConnectionState.CONNECTED && ui.state.controlSession > 0
    StemGestureSettingsContent(ui, connected, navigateBack,
        setInt = { id, value -> viewModel.setControlCommand(id, value) },
        setBoolean = { id, value -> viewModel.setControlCommand(id, value) })
}

@Composable
internal fun StemGestureSettingsContent(
    ui: AppleUiState,
    connected: Boolean,
    navigateBack: (() -> Unit)?,
    setInt: (ControlCommandIdentifier, Int) -> Unit,
    setBoolean: (ControlCommandIdentifier, Boolean) -> Unit,
) {
    StyledScaffold(title = stringResource(R.string.stem_press_swipe_settings), navigateBack = navigateBack) { top, bottom ->
        Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainer)
            .verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)
            .padding(top = top + 8.dp, bottom = bottom + 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)) {
            if (!connected) Text(stringResource(R.string.stem_controls_connect),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            StemPressTimingControls(ui, setInt, enabled = connected)
            StemVolumeSwipeControls(ui, setInt, setBoolean, enabled = connected)
        }
    }
}

/** Also shown inline in Accessibility when the separate stem settings page is unavailable. */
@Composable
internal fun StemPressTimingControls(
    ui: AppleUiState,
    setInt: (ControlCommandIdentifier, Int) -> Unit,
    enabled: Boolean = true,
) {
    for ((id, title, description) in listOf(
        Triple(ControlCommandIdentifier.DOUBLE_CLICK_INTERVAL, R.string.press_speed, R.string.press_speed_description),
        Triple(ControlCommandIdentifier.CLICK_HOLD_INTERVAL, R.string.press_and_hold_duration, R.string.press_and_hold_duration_description))) {
        val selected = ui.controlValue(id)
        StyledList(title = stringResource(title), description = stringResource(description), key = selected) {
            listOf(R.string.default_option, R.string.slower, R.string.slowest).forEachIndexed { index, label ->
                styledListItem(modifier = Modifier.testTag("stem-timing-${id.name}-$index"),
                    contentText = stringResource(label), selected = selected == index,
                    enabled = enabled, onClick = { setInt(id, index) })
            }
        }
    }
}

internal val volumeSwipeIntervalValues = listOf(0, 1, 2)

@Composable
internal fun StemVolumeSwipeControls(
    ui: AppleUiState,
    setInt: (ControlCommandIdentifier, Int) -> Unit,
    setBoolean: (ControlCommandIdentifier, Boolean) -> Unit,
    enabled: Boolean = true,
) {
    if (BaseCapability.SWIPE_FOR_VOLUME !in AirPodsSpecs.getSpec(ui.metadata.model).baseCapabilities) return
    val id = ControlCommandIdentifier.VOLUME_SWIPE_MODE
    StyledToggle(label = stringResource(R.string.volume_control), description = stringResource(R.string.volume_control_description),
        checked = ui.controlValue(id) == 1, enabled = enabled, onCheckedChange = { setBoolean(id, it) })
    val interval = ControlCommandIdentifier.VOLUME_SWIPE_INTERVAL
    val selected = ui.controlValue(interval)
    StyledList(title = stringResource(R.string.volume_swipe_speed),
        description = stringResource(R.string.volume_swipe_speed_description), key = selected) {
        listOf(R.string.default_option, R.string.longer, R.string.longest).forEachIndexed { index, label ->
            val wireValue = volumeSwipeIntervalValues[index]
            styledListItem(modifier = Modifier.testTag("stem-swipe-interval-$wireValue"),
                contentText = stringResource(label), selected = selected == wireValue,
                enabled = enabled, onClick = { setInt(interval, wireValue) })
        }
    }
}

private fun AppleUiState.controlValue(id: ControlCommandIdentifier): Int? =
    state.effectiveControl(id, settings)?.firstOrNull()?.toInt()?.and(255)
