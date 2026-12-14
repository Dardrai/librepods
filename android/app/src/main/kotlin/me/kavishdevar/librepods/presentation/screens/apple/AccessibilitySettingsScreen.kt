/*
    LibrePods - AirPods liberated from Appleâ€™s ecosystem
    Copyright (C) 2025 LibrePods contributors

    This program is free software: you can redistribute it and/or modify
    it under the terms of the GNU General Public License as published by
    the Free Software Foundation, either version 3 of the License, or
    any later version.

    This program is distributed in the hope that it will be useful,
    but WITHOUT ANY WARRANTY; without even the implied warranty of
    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
    GNU General Public License for more details.

    You should have received a copy of the GNU General Public License
    along with this program.  If not, see <https://www.gnu.org/licenses/>.
*/

package me.kavishdevar.librepods.presentation.screens.apple

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.bluetooth.att.ATTHandle
import me.kavishdevar.librepods.core.devices.AirPodsSpecs
import me.kavishdevar.librepods.core.devices.BaseCapability
import me.kavishdevar.librepods.core.devices.effectiveControl
import me.kavishdevar.librepods.presentation.components.primitives.StyledListItem
import me.kavishdevar.librepods.presentation.components.primitives.StyledScaffold
import me.kavishdevar.librepods.presentation.components.primitives.StyledSlider
import me.kavishdevar.librepods.presentation.components.primitives.StyledToggle
import me.kavishdevar.librepods.presentation.icons.LocalIcons
import me.kavishdevar.librepods.presentation.viewmodel.AppleUiState
import me.kavishdevar.librepods.presentation.viewmodel.AppleViewModel
import kotlin.math.roundToInt

@Composable
fun AccessibilitySettingsScreen(viewModel: AppleViewModel, navigateBack: (() -> Unit)?,
    navigateToHeadphoneAccommodations: () -> Unit,
    navigateToStemGestureSettings: (() -> Unit)? = null) {
    val ui by viewModel.uiState.collectAsState()
    AccessibilitySettingsContent(ui, navigateBack, navigateToHeadphoneAccommodations,
        setInt = { id, value ->
            if (id == ControlCommandIdentifier.CHIME_VOLUME)
                viewModel.setControlCommand(id, byteArrayOf(value.toByte(), 0x50))
            else viewModel.setControlCommand(id, value)
        },
        setBoolean = { id, value -> viewModel.setControlCommand(id, value) },
        setLoudSoundReduction = { viewModel.writeATTCharacteristic(ATTHandle.LOUD_SOUND_REDUCTION, byteArrayOf(if (it) 1 else 0)) },
        navigateToStemGestureSettings = navigateToStemGestureSettings)
}

@Composable
internal fun AccessibilitySettingsContent(ui: AppleUiState, navigateBack: (() -> Unit)?,
    navigateToHeadphoneAccommodations: () -> Unit,
    setInt: (ControlCommandIdentifier, Int) -> Unit,
    setBoolean: (ControlCommandIdentifier, Boolean) -> Unit,
    setLoudSoundReduction: (Boolean) -> Unit = {},
    navigateToStemGestureSettings: (() -> Unit)? = null) {
    val state = ui.state
    val capabilities = AirPodsSpecs.getSpec(ui.metadata.model).baseCapabilities
    val useGestureShortcut = BaseCapability.STEM_CONFIG in capabilities && navigateToStemGestureSettings != null
    fun value(id: ControlCommandIdentifier) = state.effectiveControl(id, ui.settings)?.firstOrNull()?.toInt()?.and(255)
    StyledScaffold(title = stringResource(R.string.accessibility), navigateBack = navigateBack) { top, bottom ->
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Spacer(Modifier.height(top))
            if (useGestureShortcut) StyledListItem(contentText = stringResource(R.string.stem_press_swipe_settings),
                onClick = navigateToStemGestureSettings)
            else StemPressTimingControls(ui, setInt)
            val oneBud = ControlCommandIdentifier.ONE_BUD_ANC_MODE
            StyledToggle(title = stringResource(R.string.noise_control),
                label = stringResource(R.string.noise_cancellation_single_airpod),
                description = stringResource(R.string.noise_cancellation_single_airpod_description),
                checked = value(oneBud) == 1,
                onCheckedChange = { setBoolean(oneBud, it) })
            if (BaseCapability.LOUD_SOUND_REDUCTION in capabilities)
                StyledToggle(label = stringResource(R.string.loud_sound_reduction),
                    description = stringResource(R.string.loud_sound_reduction_description),
                    checked = state.loudSoundReductionEnabled, enabled = ui.loudSoundReductionWritable,
                    onCheckedChange = setLoudSoundReduction)
            StyledListItem(contentText = stringResource(R.string.headphone_accommodations), onClick = navigateToHeadphoneAccommodations)
            val id = ControlCommandIdentifier.CHIME_VOLUME
            StyledSlider(label = stringResource(R.string.tone_volume), description = stringResource(R.string.tone_volume_description),
                value = value(id)?.toFloat() ?: 75f, valueRange = 0f..100f, snapPoints = listOf(75f), independent = true,
                startImageVector = LocalIcons.current.SpeakerMin, endImageVector = LocalIcons.current.SpeakerMax,
                onValueChange = { setInt(id, it.roundToInt()) })
            if (!useGestureShortcut) StemVolumeSwipeControls(ui, setInt, setBoolean)
            val sounds = ControlCommandIdentifier.IN_CASE_TONE_CONFIG
            if (state.effectiveControl(sounds, ui.settings) != null) {
                StyledToggle(label = stringResource(R.string.charging_case_sounds), checked = value(sounds) == 1,
                    onCheckedChange = { setBoolean(sounds, it) })
            }
            Spacer(Modifier.height(bottom))
        }
    }
}
