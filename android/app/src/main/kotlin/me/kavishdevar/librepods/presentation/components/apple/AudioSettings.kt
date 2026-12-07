/*
    LibrePods - AirPods liberated from Apple’s ecosystem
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

@file:OptIn(ExperimentalEncodingApi::class)

package me.kavishdevar.librepods.presentation.components.apple

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.presentation.components.primitives.StyledList
import me.kavishdevar.librepods.presentation.components.primitives.StyledListScope
import me.kavishdevar.librepods.presentation.components.primitives.StyledSlider
import me.kavishdevar.librepods.presentation.components.primitives.styledListItem
import me.kavishdevar.librepods.presentation.components.primitives.styledToggle
import me.kavishdevar.librepods.utils.NativeGameModePolicy
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.math.roundToInt

@Composable
fun AudioSettings(
    adaptiveVolumeCapability: Boolean,
    conversationAwarenessCapability: Boolean,
    loudSoundReductionCapability: Boolean,
    customEqCapability: Boolean,

    adaptiveVolumeChecked: Boolean,
    onAdaptiveVolumeCheckedChange: (Boolean) -> Unit,

    conversationAwarenessChecked: Boolean,
    onConversationAwarenessCheckedChange: (Boolean) -> Unit,

    loudSoundReductionChecked: Boolean,
    onLoudSoundReductionCheckedChange: (Boolean) -> Unit,

    navigateToEqualizer: () -> Unit,

    gameModeVisible: Boolean = false,
    gameModeEnabled: Boolean = false,
    gameModeChecked: Boolean = false,
    gameModeDescription: String? = null,
    onGameModeChanged: (Boolean) -> Unit = {},
    adaptiveVolumeEnabled: Boolean = true,
    conversationAwarenessEnabled: Boolean = true,
    loudSoundReductionEnabled: Boolean = false,
    conversationPlaybackContent: (@Composable () -> Unit)? = null,
    spatialAudioContent: (@Composable StyledListScope.() -> Unit)? = null,
    gameModeTargetMs: Int? = null,
    onGameModeTargetChanged: (Int) -> Unit = {},
    gameModeAdaptiveBuffer: Boolean? = null,
    gameModeActiveTargetMs: Int? = null,
    gameModeTargetFeedback: String = "",
    onGameModeAdaptiveBufferChanged: (Boolean) -> Unit = {},
) {
    val anySettingShown = adaptiveVolumeCapability || conversationAwarenessCapability || loudSoundReductionCapability ||
        customEqCapability || gameModeVisible || spatialAudioContent != null
    if (anySettingShown) {
        StyledList(title = stringResource(R.string.audio), key = conversationAwarenessChecked) {
            spatialAudioContent?.invoke(this)
            if (gameModeVisible) {
                styledToggle(
                    label = stringResource(R.string.native_game_mode),
                    description = gameModeDescription,
                    checked = gameModeChecked,
                    enabled = gameModeEnabled || gameModeChecked,
                    onCheckedChange = onGameModeChanged,
                )
                if (gameModeTargetMs != null) {
                    if (gameModeAdaptiveBuffer != null) {
                        styledToggle(
                            label = stringResource(R.string.native_game_mode_adaptive_buffer),
                            description = if (gameModeAdaptiveBuffer && gameModeActiveTargetMs != null) {
                                stringResource(R.string.native_game_mode_adaptive_buffer_active, gameModeActiveTargetMs,
                                    gameModeTargetFeedback)
                            } else stringResource(R.string.native_game_mode_adaptive_buffer_description),
                            checked = gameModeAdaptiveBuffer,
                            onCheckedChange = onGameModeAdaptiveBufferChanged,
                        )
                    }
                    item { index, count ->
                        val range = NativeGameModePolicy.TARGET_RANGE_MS
                        var preview by remember(gameModeTargetMs) { mutableFloatStateOf(gameModeTargetMs.toFloat()) }
                        StyledSlider(
                            label = stringResource(if (gameModeAdaptiveBuffer == true) R.string.native_game_mode_minimum_target
                                else R.string.native_game_mode_target, preview.roundToInt()),
                            value = preview,
                            valueRange = range.first.toFloat()..range.last.toFloat(),
                            steps = range.last - range.first - 1,
                            independent = true,
                            onValueChange = { preview = it },
                            onValueChangeFinished = {
                                val selected = preview.roundToInt()
                                if (selected != gameModeTargetMs) onGameModeTargetChanged(selected)
                            },
                            onValueChangeCanceled = { preview = gameModeTargetMs.toFloat() },
                            index = index,
                            count = count,
                        )
                    }
                }
            }
            if (adaptiveVolumeCapability) {
                styledToggle(
                    label = stringResource(R.string.personalized_volume),
                    description = stringResource(R.string.personalized_volume_description),
                    checked = adaptiveVolumeChecked,
                    enabled = adaptiveVolumeEnabled,
                    onCheckedChange = onAdaptiveVolumeCheckedChange,
                )
            }

            if (loudSoundReductionCapability) {
                styledToggle(
                    label = stringResource(R.string.loud_sound_reduction),
                    description = stringResource(R.string.loud_sound_reduction_description),
                    checked = loudSoundReductionChecked,
                    enabled = loudSoundReductionEnabled,
                    onCheckedChange = onLoudSoundReductionCheckedChange,
                )
            }

            if (customEqCapability) {
                styledListItem(
                    contentText = stringResource(R.string.equalizer),
                    onClick = navigateToEqualizer,
                )
            }

            if (conversationAwarenessCapability) {
                styledToggle(
                    label = stringResource(R.string.conversation_awareness),
                    description = stringResource(R.string.conversation_awareness_description),
                    checked = conversationAwarenessChecked,
                    enabled = conversationAwarenessEnabled,
                    onCheckedChange = onConversationAwarenessCheckedChange,
                )
            }
        }
        if (conversationAwarenessCapability && conversationAwarenessChecked && conversationPlaybackContent != null) {
            Spacer(Modifier.height(12.dp))
            conversationPlaybackContent()
        }
    }
}
