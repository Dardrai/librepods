/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.screens.apple

import android.text.format.DateFormat
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import java.text.NumberFormat
import java.util.Date
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.devices.BatteryComponent
import me.kavishdevar.librepods.core.devices.BatteryStatus
import me.kavishdevar.librepods.core.devices.CHARGE_TO_FULL_WINDOW_HOURS
import me.kavishdevar.librepods.core.devices.ChargeReading
import me.kavishdevar.librepods.core.devices.ChargeToFullOutcome
import me.kavishdevar.librepods.presentation.components.primitives.StyledButton
import me.kavishdevar.librepods.presentation.utils.chargingStateLabel

internal data class ChargeToFullUiState(
    val unavailableReason: ChargeToFullOutcome? = null,
    val requesting: Boolean = false,
    val requestedUntilSeconds: Long? = null,
    val failure: ChargeToFullOutcome? = null,
    val readings: List<ChargeReading> = emptyList(),
) {
    val enabled: Boolean get() = !requesting && unavailableReason == null
}

@Composable
internal fun ChargeToFullControl(state: ChargeToFullUiState, onRequest: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            pluralStringResource(R.plurals.charge_to_full_description,
                CHARGE_TO_FULL_WINDOW_HOURS, CHARGE_TO_FULL_WINDOW_HOURS),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        StyledButton(
            modifier = Modifier.fillMaxWidth().testTag("charge-to-full"),
            enabled = state.enabled,
            onClick = onRequest,
        ) {
            if (state.requesting) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
            }
            Text(stringResource(if (state.requesting) R.string.charge_to_full_sending else R.string.charge_to_full))
        }
        ChargeToFullStatus(state)
    }
}

@Composable
private fun ChargeToFullStatus(state: ChargeToFullUiState) {
    if (state.requesting) return
    val currentIssue = state.unavailableReason ?: state.failure
    if (currentIssue != null) {
        Text(
            stringResource(chargeToFullProblemText(currentIssue)),
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.bodyMedium,
            color = if (state.unavailableReason == null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    val end = Date((state.requestedUntilSeconds ?: return) * 1000)
    val context = LocalContext.current
    Text(
        stringResource(R.string.charge_to_full_requested,
            DateFormat.getDateFormat(context).format(end), DateFormat.getTimeFormat(context).format(end)),
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        style = MaterialTheme.typography.bodyMedium,
    )
    if (state.readings.isEmpty()) {
        Text(stringResource(R.string.charge_to_full_waiting), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(R.string.charge_to_full_reports), style = MaterialTheme.typography.labelLarge)
        val percent = NumberFormat.getPercentInstance(LocalConfiguration.current.locales[0])
        for ((reading, start) in state.readings) {
            val side = stringResource(if (reading.component == BatteryComponent.LEFT) R.string.left else R.string.right)
            val level = percent.format(reading.level / 100.0)
            val change = if (start == null || start == reading.level) level else
                stringResource(R.string.charge_to_full_change, percent.format(start / 100.0), level)
            val label = when (reading.status) {
                BatteryStatus.NOT_CHARGING -> R.string.charge_to_full_not_charging
                else -> reading.status.chargingStateLabel()
            }
            val row = stringResource(R.string.charge_to_full_level, side, change)
            Text(if (label == null) row else stringResource(R.string.charge_to_full_status, row, stringResource(label)),
                style = MaterialTheme.typography.bodyMedium)
        }
    }
}

private fun chargeToFullProblemText(outcome: ChargeToFullOutcome): Int = when (outcome) {
    ChargeToFullOutcome.CHARGE_LIMIT_NOT_ENABLED -> R.string.charge_to_full_enable_limit
    ChargeToFullOutcome.INVALID_CLOCK -> R.string.charge_to_full_invalid_clock
    ChargeToFullOutcome.UNSUPPORTED -> R.string.charge_to_full_unsupported
    ChargeToFullOutcome.WRITE_FAILED -> R.string.charge_to_full_interrupted
    ChargeToFullOutcome.BUSY -> R.string.charge_to_full_busy
    else -> R.string.charge_to_full_not_ready
}
