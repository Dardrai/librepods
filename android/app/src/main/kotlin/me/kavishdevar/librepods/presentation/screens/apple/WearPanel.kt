/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.screens.apple

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.aacp.StemTestState
import me.kavishdevar.librepods.core.bluetooth.aacp.WearQuery
import me.kavishdevar.librepods.core.bluetooth.aacp.WearSource
import me.kavishdevar.librepods.core.bluetooth.aacp.WearTelemetry

@Composable
internal fun WearPanel(wear: WearTelemetry, primaryRole: Int?, test: StemTestState, available: Boolean, read: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.stem_service_wear), style = MaterialTheme.typography.titleMedium)
            Text(primaryLabel(primaryRole), style = MaterialTheme.typography.labelLarge)
            val last = wear.state?.let { stringResource(R.string.stem_wear_last, wearLabel(it)) }
            Text(last ?: stringResource(R.string.stem_test_empty), style = MaterialTheme.typography.bodyMedium)
            WearDetails(wear)
            WearFeedback(wear.query)
            OutlinedButton(onClick = read, enabled = available && test.canReadWear && wear.query != WearQuery.READING) {
                Text(stringResource(R.string.stem_wear_read))
            }
        }
    }
}

@Composable
internal fun primaryLabel(role: Int?): String = stringResource(when (role) {
    1 -> R.string.stem_wear_left
    2 -> R.string.stem_wear_right
    else -> R.string.stem_wear_unassigned
})

@Composable
internal fun WearFeedback(query: WearQuery) {
    val message = when (query) {
        WearQuery.READY -> null
        WearQuery.READING -> R.string.stem_wear_reading
        WearQuery.BUSY -> R.string.stem_wear_busy
        WearQuery.NO_REPLY -> R.string.stem_wear_no_reply
        WearQuery.FAILED -> R.string.stem_wear_error
    }
    message?.let { Text(stringResource(it), style = MaterialTheme.typography.bodySmall) }
}

@Composable
internal fun WearDetails(wear: WearTelemetry, showCounts: Boolean = true) {
    val source = when (wear.source) {
        WearSource.INPUT -> stringResource(R.string.stem_wear_event)
        WearSource.READ -> stringResource(R.string.stem_wear_manual)
        WearSource.FOLLOW -> stringResource(R.string.wear_follow_source)
        null -> null
    }
    val age = wear.ageSeconds?.let { stringResource(R.string.stem_wear_age, it) }
    val counts = if (showCounts && wear.reports > 0) stringResource(R.string.stem_wear_counts, wear.reports, wear.changes) else null
    val hint = wear.hint?.takeIf { it > 0 }?.let { stringResource(R.string.stem_wear_hint, it) }
    val details = listOfNotNull(source, age, counts, hint).joinToString(" · ")
    if (details.isNotEmpty()) {
        Text(details, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun wearLabel(value: Int): String = when (value) {
    0 -> stringResource(R.string.stem_wear_disabled)
    1 -> stringResource(R.string.stem_wear_in)
    2 -> stringResource(R.string.stem_wear_detecting)
    3 -> stringResource(R.string.stem_wear_table)
    4 -> stringResource(R.string.stem_wear_closed)
    5 -> stringResource(R.string.stem_wear_open)
    6 -> stringResource(R.string.stem_wear_out)
    7 -> stringResource(R.string.stem_wear_pocket)
    8 -> stringResource(R.string.stem_wear_maybe)
    9 -> stringResource(R.string.stem_wear_leds)
    else -> stringResource(R.string.stem_wear_unknown, value)
}
