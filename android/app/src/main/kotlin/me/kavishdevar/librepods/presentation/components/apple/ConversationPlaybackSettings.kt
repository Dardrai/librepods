package me.kavishdevar.librepods.presentation.components.apple

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.devices.AppleSettings
import me.kavishdevar.librepods.presentation.components.primitives.StyledListItemOrientation
import me.kavishdevar.librepods.presentation.components.primitives.StyledListSection
import me.kavishdevar.librepods.presentation.components.primitives.StyledSlider
import me.kavishdevar.librepods.presentation.components.primitives.styledListItem
import me.kavishdevar.librepods.presentation.components.primitives.styledListSection
import me.kavishdevar.librepods.presentation.components.primitives.styledToggle
import me.kavishdevar.librepods.utils.validConversationLevels
import java.text.NumberFormat
import kotlin.math.roundToInt
import me.kavishdevar.librepods.presentation.search.settingsSearchTarget

@Composable
internal fun conversationPlaybackSection(
    settings: AppleSettings,
    updateSettings: ((AppleSettings) -> AppleSettings) -> Unit,
): StyledListSection {
    val first = settings.conversationAwarenessVolume
    val second = settings.conversationAwarenessReducedVolume
    val pause = settings.conversationAwarenessPauseMusicEnabled
    val relative = settings.relativeConversationAwarenessVolumeEnabled
    if (!settings.validConversationLevels()) {
        return styledListSection(key = "conversation-playback", title = stringResource(R.string.conversation_playback)) {
            KeyedRow("reset", "navigation") {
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
        }
    }

    return styledListSection(key = "conversation-playback", title = stringResource(R.string.conversation_playback)) {
        KeyedRow("pause-music", "toggle") {
            styledToggle(
                label = stringResource(R.string.conversation_awareness_pause_music),
                description = stringResource(R.string.conversation_awareness_pause_music_description),
                checked = pause,
                onCheckedChange = { value -> updateSettings { it.copy(conversationAwarenessPauseMusicEnabled = value) } },
            )
        }
        KeyedRow("relative-volume", "toggle") {
            styledToggle(
                label = stringResource(R.string.relative_conversation_awareness_volume),
                description = stringResource(R.string.relative_conversation_awareness_volume_description),
                checked = relative,
                enabled = !pause,
                onCheckedChange = { value -> updateSettings { it.copy(relativeConversationAwarenessVolumeEnabled = value) } },
            )
        }
        item(key = "speaking-volume", contentType = "conversation-volume-slider") { index, count ->
            ConversationVolumeSlider(label = stringResource(R.string.conversation_volume_first), relative = relative,
                value = first, onValueChange = { value ->
                    val selected = value.roundToInt().toFloat()
                    updateSettings { it.copy(conversationAwarenessVolume = selected,
                        conversationAwarenessReducedVolume = it.conversationAwarenessReducedVolume.coerceAtMost(selected)) }
                },
                valueRange = 0f..100f, enabled = !pause, index = index, count = count)
        }
        item(key = "second-stage-volume", contentType = "conversation-volume-slider") { index, count ->
            ConversationVolumeSlider(label = stringResource(R.string.conversation_volume_second), relative = relative,
                value = second, onValueChange = { value ->
                    updateSettings { it.copy(conversationAwarenessReducedVolume =
                        value.roundToInt().toFloat().coerceAtMost(it.conversationAwarenessVolume)) }
                },
                valueRange = 0f..first.coerceAtLeast(1f),
                enabled = !pause && first > 0, index = index, count = count)
        }
    }
}

@Composable
private fun ConversationVolumeSlider(label: String, relative: Boolean, value: Float, onValueChange: (Float) -> Unit,
    valueRange: ClosedFloatingPointRange<Float>, enabled: Boolean, index: Int, count: Int) {
    val locale = LocalConfiguration.current.locales[0]
    val percent = remember(locale) { NumberFormat.getPercentInstance(locale).apply { maximumFractionDigits = 2 } }
    val level = stringResource(if (relative) R.string.conversation_volume_relative else R.string.conversation_volume_absolute,
        percent.format(value.toDouble() / 100))
    Column(Modifier.fillMaxWidth().settingsSearchTarget(label).semantics(mergeDescendants = true) {
        contentDescription = label
        // The second slider's range ends at the first level. Announce the actual volume.
        stateDescription = level
        progressBarRangeInfo = ProgressBarRangeInfo(value, valueRange)
        if (enabled) setProgress {
            if (!it.isFinite()) false else { onValueChange(it.coerceIn(valueRange)); true }
        } else disabled()
    }) {
        Text(stringResource(R.string.conversation_volume_summary, label, level),
            Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 1f else 0.38f))
        // Expose one named progress action across both themes.
        Box(Modifier.clearAndSetSemantics {}) {
            // Both tracks use the same scale so the lower level also looks lower.
            StyledSlider(value = value, onValueChange = { onValueChange(it.coerceIn(valueRange)) }, valueRange = 0f..100f,
                enabled = enabled, index = index, count = count)
        }
    }
}
