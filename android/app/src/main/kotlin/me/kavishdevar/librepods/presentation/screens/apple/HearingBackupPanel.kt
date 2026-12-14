/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.screens.apple

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.SoundEffectOnInteraction
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.presentation.components.primitives.StyledList
import me.kavishdevar.librepods.presentation.components.primitives.StyledListItemOrientation
import me.kavishdevar.librepods.presentation.components.primitives.styledListItem

enum class HearingBackupAction { SAVE, VERIFY, RESTORE, TRIAL }

enum class HearingBackupStatus {
    LOADING, EMPTY, STORED, BUSY, SAVED, MATCH, DIFFERENT, GUARDED, RESTORED,
    PARTIAL, RECHECK, UNAVAILABLE, UNREADABLE, FAILED, WAIT_FOR_SWIPE, TRIAL_WRITTEN
}

@Composable
internal fun HearingBackupPanel(
    status: HearingBackupStatus,
    changes: List<String> = emptyList(),
    coverage: String? = null,
    canTest: Boolean = false,
    onAction: (HearingBackupAction) -> Unit,
) {
    // A restore prompt belongs only to the current review, never a resumed activity.
    val trial = canTest && status == HearingBackupStatus.MATCH
    var confirming by remember(status, changes, coverage, trial) { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { confirming = false }
    val message = when (status) {
        HearingBackupStatus.LOADING -> R.string.hearing_backup_loading
        HearingBackupStatus.EMPTY -> R.string.hearing_backup_scope
        HearingBackupStatus.STORED -> R.string.hearing_backup_stored
        HearingBackupStatus.BUSY -> R.string.hearing_backup_busy
        HearingBackupStatus.SAVED -> R.string.hearing_backup_saved
        HearingBackupStatus.MATCH -> R.string.hearing_backup_match
        HearingBackupStatus.TRIAL_WRITTEN -> R.string.hearing_trial_written
        HearingBackupStatus.DIFFERENT -> R.string.hearing_backup_different
        HearingBackupStatus.GUARDED -> R.string.hearing_backup_guarded
        HearingBackupStatus.RESTORED -> R.string.hearing_backup_restored
        HearingBackupStatus.PARTIAL -> R.string.hearing_backup_partial
        HearingBackupStatus.RECHECK -> R.string.hearing_backup_recheck
        HearingBackupStatus.WAIT_FOR_SWIPE -> R.string.hearing_backup_wait_for_swipe
        HearingBackupStatus.UNAVAILABLE -> R.string.hearing_backup_unavailable
        HearingBackupStatus.UNREADABLE -> R.string.hearing_backup_unreadable
        HearingBackupStatus.FAILED -> R.string.hearing_backup_failed
    }
    val differences = if (status == HearingBackupStatus.DIFFERENT || status == HearingBackupStatus.GUARDED) {
        changes.joinToString("\n") { "• $it" }.ifEmpty { null }
    } else null
    SoundEffectOnInteraction(enabled = false) {
        StyledList(
            title = stringResource(R.string.hearing_backup_title),
            description = stringResource(R.string.hearing_backup_storage),
            key = status to trial,
        ) {
            styledListItem(
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                contentText = stringResource(message),
                supportingText = listOfNotNull(differences, coverage).joinToString("\n").ifBlank { null },
                orientation = StyledListItemOrientation.Vertical,
            )
            when (status) {
                HearingBackupStatus.EMPTY -> styledListItem(
                    contentText = stringResource(R.string.hearing_backup_save),
                    onClick = { onAction(HearingBackupAction.SAVE) },
                )
                HearingBackupStatus.STORED, HearingBackupStatus.SAVED, HearingBackupStatus.MATCH,
                HearingBackupStatus.DIFFERENT, HearingBackupStatus.GUARDED,
                HearingBackupStatus.RESTORED, HearingBackupStatus.TRIAL_WRITTEN, HearingBackupStatus.RECHECK -> styledListItem(
                    contentText = stringResource(R.string.hearing_backup_compare),
                    onClick = { onAction(HearingBackupAction.VERIFY) },
                )
                else -> Unit
            }
            if (trial || status == HearingBackupStatus.DIFFERENT) {
                styledListItem(contentText = stringResource(if (trial) R.string.hearing_trial_action else R.string.hearing_backup_restore),
                    onClick = { confirming = true })
            }
        }
        if (confirming && (trial || status == HearingBackupStatus.DIFFERENT)) {
            AlertDialog(
                onDismissRequest = { confirming = false },
                title = { Text(stringResource(if (trial) R.string.hearing_trial_question else R.string.hearing_backup_question)) },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        differences?.let { Text(it) }
                        Text(stringResource(if (trial) R.string.hearing_trial_warning else R.string.hearing_backup_warning))
                    }
                },
                confirmButton = {
                    SoundEffectOnInteraction(enabled = false) {
                        TextButton(onClick = {
                            if (confirming) {
                                confirming = false
                                onAction(if (trial) HearingBackupAction.TRIAL else HearingBackupAction.RESTORE)
                            }
                        }) {
                            Text(stringResource(if (trial) R.string.hearing_trial_confirm else R.string.hearing_backup_confirm),
                                color = MaterialTheme.colorScheme.error)
                        }
                    }
                },
                dismissButton = {
                    SoundEffectOnInteraction(enabled = false) {
                        TextButton(onClick = { confirming = false }) { Text(stringResource(R.string.cancel)) }
                    }
                },
            )
        }
    }
}
