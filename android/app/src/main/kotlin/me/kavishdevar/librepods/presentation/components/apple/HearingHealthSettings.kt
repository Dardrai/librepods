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

import android.os.Build
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import me.kavishdevar.librepods.BuildConfig
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.presentation.components.primitives.StyledList
import me.kavishdevar.librepods.presentation.components.primitives.StyledListItem
import me.kavishdevar.librepods.presentation.components.primitives.styledListItem

internal enum class HearingCheckPage(val title: Int) {
    FIT(R.string.acoustic_seal_test), SENSORS(R.string.hearing_sensor_checks)
}

internal fun hearingCheckPage(
    sdk: Int = Build.VERSION.SDK_INT,
    fitSound: Boolean = BuildConfig.HAS_EAR_TIP_FIT_SOUND,
    privateBench: Boolean = BuildConfig.HEARING_BENCH,
): HearingCheckPage? = when {
    sdk < 36 -> null
    fitSound -> HearingCheckPage.FIT
    privateBench -> HearingCheckPage.SENSORS
    else -> null
}

@Composable
fun HearingHealthSettings(
    hasPPECapability: Boolean,
    hasHearingAidCapability: Boolean,
    navigateToHearingProtection: () -> Unit,
    navigateToHearingAid: () -> Unit,
    navigateToSeal: (() -> Unit)? = null,
) {
    val page = navigateToSeal?.let { hearingCheckPage() }
    if (hasPPECapability && hasHearingAidCapability || page != null) {
        StyledList(title = stringResource(R.string.hearing_health), key = Triple(hasPPECapability, hasHearingAidCapability, page)) {
            if (page != null) styledListItem(
                contentText = stringResource(page.title),
                onClick = navigateToSeal
            )
            if (hasPPECapability) styledListItem(
                contentText = stringResource(R.string.hearing_protection),
                onClick = navigateToHearingProtection
            )

            if (hasHearingAidCapability) styledListItem(
                contentText = stringResource(R.string.hearing_aid),
                onClick = navigateToHearingAid
            )
        }
    } else if (hasHearingAidCapability) {
        StyledListItem(
            contentText =  stringResource(R.string.hearing_aid),
            onClick = navigateToHearingAid
        )
    } else if (hasPPECapability) {
        StyledListItem(
            title = stringResource(R.string.hearing_health),
            contentText =  stringResource(R.string.hearing_protection),
            onClick = navigateToHearingProtection
        )
    }
}
