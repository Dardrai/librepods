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

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.presentation.components.primitives.StyledList
import me.kavishdevar.librepods.presentation.components.primitives.StyledListScope
import me.kavishdevar.librepods.presentation.components.primitives.styledToggle
import kotlin.io.encoding.ExperimentalEncodingApi

@Composable
fun ConnectionSettings(
    automaticEarDetectionEnabled: Boolean,
    onAutomaticEarDetectionChanged: (Boolean) -> Unit,
    automaticConnectionEnabled: Boolean,
    onAutomaticConnectionChanged: (Boolean) -> Unit,
    pauseWhenRemoved: Boolean? = null,
    onPauseWhenRemovedChanged: (Boolean) -> Unit = {},
    earDetectionEnabled: Boolean = true,
    showAutomaticConnection: Boolean = true,
    automaticConnectionWritable: Boolean = true,
    earDetectionDescription: String? = null,
    additionalControls: @Composable StyledListScope.() -> Unit = {},

) {
    StyledList(title = stringResource(R.string.airpods_connection_settings)) {
        styledToggle(
            label = stringResource(R.string.ear_detection),
            checked = automaticEarDetectionEnabled,
            enabled = earDetectionEnabled,
            description = earDetectionDescription,
            onCheckedChange = onAutomaticEarDetectionChanged
        )

        if (pauseWhenRemoved != null) {
            styledToggle(
                label = stringResource(R.string.pause_when_removed),
                description = stringResource(if (automaticEarDetectionEnabled) R.string.pause_when_removed_description
                    else R.string.pause_when_removed_ear_detection_required),
                checked = pauseWhenRemoved,
                enabled = automaticEarDetectionEnabled,
                onCheckedChange = onPauseWhenRemovedChanged,
            )
        }

        if (showAutomaticConnection) styledToggle(
            label = stringResource(R.string.automatically_connect),
            description = stringResource(R.string.automatically_connect_description),
            checked = automaticConnectionEnabled,
            enabled = automaticConnectionWritable,
            onCheckedChange = onAutomaticConnectionChanged
        )

        additionalControls()
    }
}
