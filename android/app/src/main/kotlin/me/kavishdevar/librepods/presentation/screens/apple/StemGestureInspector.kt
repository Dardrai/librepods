/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.screens.apple

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material3.Card
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.aacp.StemEvent
import me.kavishdevar.librepods.core.bluetooth.aacp.StemEventKind
import me.kavishdevar.librepods.core.bluetooth.aacp.StemGestureHistory

@Composable
internal fun StemGestureInspector(history: StemGestureHistory) {
    val latest = history.recent.firstOrNull()
    val colors = MaterialTheme.colorScheme
    val type = MaterialTheme.typography
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(R.string.stem_events_title), style = type.labelLarge)
            if (latest == null) {
                Text(stringResource(R.string.stem_events_waiting), color = colors.onSurfaceVariant, style = type.bodyMedium)
                return@Column
            }
            var expanded by remember { mutableStateOf(false) }
            Text(stringResource(R.string.stem_events_counts, history.presses, history.releases, history.recognized),
                color = colors.onSurfaceVariant, style = type.bodySmall)
            TextButton(onClick = { expanded = !expanded }, modifier = Modifier.fillMaxWidth()) {
                Text(if (expanded) stringResource(R.string.stem_events_recent) else eventLabel(latest),
                    modifier = Modifier.weight(1f), style = type.titleSmall)
                Icon(if (expanded) Icons.Outlined.KeyboardArrowUp else Icons.Outlined.KeyboardArrowDown,
                    contentDescription = stringResource(if (expanded) R.string.stem_events_hide else R.string.stem_events_show))
            }
            if (expanded) {
                history.recent.forEach { event ->
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(eventLabel(event), style = type.bodyMedium, modifier = Modifier.weight(1f))
                        Text(stringResource(R.string.stem_events_codes, event.edge, event.classifier),
                            color = colors.onSurfaceVariant, style = type.labelSmall)
                    }
                }
            }
        }
    }
}

@Composable
private fun eventLabel(event: StemEvent) = stringResource(when (event.kind) {
    StemEventKind.DOWN -> R.string.stem_events_down
    StemEventKind.UP -> R.string.stem_events_up
    StemEventKind.SINGLE -> R.string.stem_press_single
    StemEventKind.DOUBLE -> R.string.stem_press_double
    StemEventKind.HOLD -> R.string.press_and_hold
    StemEventKind.TRIPLE -> R.string.stem_press_triple
    StemEventKind.SWIPE_UP -> R.string.stem_events_swipe_up
    StemEventKind.SWIPE_DOWN -> R.string.stem_events_swipe_down
    StemEventKind.UNKNOWN -> R.string.stem_events_unknown
})
