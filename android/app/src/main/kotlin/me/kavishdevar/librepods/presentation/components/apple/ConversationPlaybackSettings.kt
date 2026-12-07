package me.kavishdevar.librepods.presentation.components.apple

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.unit.dp
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.devices.AppleSettings
import me.kavishdevar.librepods.presentation.components.primitives.StyledList
import me.kavishdevar.librepods.presentation.components.primitives.StyledListItemOrientation
import me.kavishdevar.librepods.presentation.components.primitives.StyledSlider
import me.kavishdevar.librepods.presentation.components.primitives.styledListItem
import me.kavishdevar.librepods.presentation.components.primitives.styledToggle
import kotlin.math.roundToInt

@Composable
internal fun ConversationPlaybackSettings(
    settings: AppleSettings,
    updateSettings: ((AppleSettings) -> AppleSettings) -> Unit,
) {
    val first = settings.conversationAwarenessVolume
    val second = settings.conversationAwarenessReducedVolume
    val validPolicy = first.isFinite() && second.isFinite() && first in 0f..100f && second in 0f..first
    if (!validPolicy) {
        StyledList(title = stringResource(R.string.conversation_playback)) {
            styledListItem(
                contentText = stringResource(R.string.conversation_volume_reset),
                orientation = StyledListItemOrientation.Vertical,
                supportingText = stringResource(R.string.conversation_volume_invalid),
                onClick = {
                    val defaults = AppleSettings()
                    updateSettings { it.copy(conversationAwarenessVolume = defaults.conversationAwarenessVolume,
                        conversationAwarenessReducedVolume = defaults.conversationAwarenessReducedVolume) }
                },
            )
        }
        return
    }

    StyledList(title = stringResource(R.string.conversation_playback), key = first to second) {
        styledToggle(label = stringResource(R.string.relative_conversation_awareness_volume),
            description = stringResource(R.string.relative_conversation_awareness_volume_description),
            checked = settings.relativeConversationAwarenessVolumeEnabled, onCheckedChange = { value -> updateSettings { it.copy(relativeConversationAwarenessVolumeEnabled = value) } })
        item { index, count ->
            ConversationVolumeSlider(label = stringResource(R.string.conversation_volume_first, conversationPercent(settings.conversationAwarenessVolume)),
                value = first, onValueChange = { value ->
                    val selected = value.roundToInt().toFloat()
                    updateSettings { it.copy(conversationAwarenessVolume = selected,
                        conversationAwarenessReducedVolume = it.conversationAwarenessReducedVolume.coerceAtMost(selected)) }
                },
                valueRange = 0f..100f, enabled = true, index = index, count = count)
        }
        item { index, count ->
            ConversationVolumeSlider(label = stringResource(R.string.conversation_volume_second, conversationPercent(settings.conversationAwarenessReducedVolume)),
                value = second, onValueChange = { value ->
                    updateSettings { it.copy(conversationAwarenessReducedVolume =
                        value.roundToInt().toFloat().coerceAtMost(it.conversationAwarenessVolume)) }
                },
                valueRange = 0f..first.coerceAtLeast(1f),
                enabled = first > 0, index = index, count = count)
        }
        styledToggle(label = stringResource(R.string.conversation_awareness_pause_music),
            description = stringResource(R.string.conversation_awareness_pause_music_description),
            checked = settings.conversationAwarenessPauseMusicEnabled, onCheckedChange = { value -> updateSettings { it.copy(conversationAwarenessPauseMusicEnabled = value) } })
    }
}

private fun conversationPercent(value: Float): String = if (value.isFinite())
    java.math.BigDecimal(value.toString()).stripTrailingZeros().toPlainString() else "—"

@Composable
private fun ConversationVolumeSlider(label: String, value: Float, onValueChange: (Float) -> Unit,
    valueRange: ClosedFloatingPointRange<Float>, enabled: Boolean, index: Int, count: Int) {
    val valid = value.isFinite() && valueRange.endInclusive.isFinite() && valueRange.endInclusive > valueRange.start && value in valueRange
    val range = if (valid) valueRange else 0f..100f
    val current = if (valid) value.coerceIn(range) else 0f
    Column(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {
        contentDescription = label
        progressBarRangeInfo = ProgressBarRangeInfo(current, range)
        if (enabled && valid) setProgress {
            if (!it.isFinite()) false else { onValueChange(it.coerceIn(range)); true }
        } else disabled()
    }) {
        // The incumbent Apple slider does not render its label; keep both designs named and accessible.
        Text(label, Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp),
            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
        StyledSlider(value = current, onValueChange = onValueChange, valueRange = range,
            enabled = enabled && valid, index = index, count = count)
    }
}
