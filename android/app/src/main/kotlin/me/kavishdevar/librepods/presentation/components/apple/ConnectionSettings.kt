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

package me.kavishdevar.librepods.presentation.components.apple

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.presentation.components.primitives.StyledListSection
import me.kavishdevar.librepods.presentation.components.primitives.styledListSection
import me.kavishdevar.librepods.presentation.components.primitives.styledToggle

@Composable
fun connectionSettingsSection(
    automaticEarDetectionEnabled: Boolean,
    onAutomaticEarDetectionChanged: (Boolean) -> Unit,
    automaticConnectionEnabled: Boolean,
    onAutomaticConnectionChanged: (Boolean) -> Unit,
    pauseWhenRemoved: Boolean,
    onPauseWhenRemovedChanged: (Boolean) -> Unit,
    additionalControls: StyledListSection? = null,
): StyledListSection = styledListSection(key = "connection", title = stringResource(R.string.airpods_connection_settings)) {
    KeyedRow("ear-detection", "toggle") {
        styledToggle(
            label = stringResource(R.string.ear_detection),
            checked = automaticEarDetectionEnabled,
            onCheckedChange = onAutomaticEarDetectionChanged
        )
    }

    KeyedRow("pause-when-removed", "toggle") {
        styledToggle(
            label = stringResource(R.string.pause_when_removed),
            description = stringResource(if (automaticEarDetectionEnabled) R.string.pause_when_removed_description
                else R.string.pause_when_removed_ear_detection_required),
            checked = pauseWhenRemoved,
            enabled = automaticEarDetectionEnabled,
            onCheckedChange = onPauseWhenRemovedChanged,
        )
    }

    KeyedRow("automatic-connection", "toggle") {
        styledToggle(
            label = stringResource(R.string.automatically_connect),
            description = stringResource(R.string.automatically_connect_description),
            checked = automaticConnectionEnabled,
            onCheckedChange = onAutomaticConnectionChanged
        )
    }

    additionalControls?.let { items.addAll(it.rows) }
}
