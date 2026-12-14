/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.screens.apple

import androidx.compose.runtime.*
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.BuildConfig
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.AppleState
import me.kavishdevar.librepods.core.devices.HearingBackup
import me.kavishdevar.librepods.core.devices.HearingChange
import me.kavishdevar.librepods.core.devices.HearingReading
import me.kavishdevar.librepods.core.devices.HearingRestoreResult
import me.kavishdevar.librepods.core.devices.hearingBackupPair
import me.kavishdevar.librepods.core.devices.readHearingBackup
import me.kavishdevar.librepods.core.devices.restoreHearingBackup
import me.kavishdevar.librepods.presentation.viewmodel.AppleViewModel
import me.kavishdevar.librepods.utils.HearingBackupStore
import me.kavishdevar.librepods.presentation.screens.apple.HearingBackupStatus.*

private class BackupView(
    val status: HearingBackupStatus,
    val saved: HearingBackup? = null,
    val reading: HearingReading? = null,
) {
    val changes = if (saved != null && reading != null) saved.changesFrom(reading.profile) else emptySet()
}

private class BackupSession(private val device: AppleDevice, private val pair: String, private val session: Long) {
    private val store = HearingBackupStore(device.context)

    suspend fun perform(action: HearingBackupAction? = null, previous: BackupView? = null): BackupView =
        withContext(Dispatchers.IO) {
            val saved = try {
                store.load(pair)?.let { HearingBackup.decode(pair, it) ?: return@withContext BackupView(UNREADABLE) }
            } catch (_: Exception) {
                return@withContext BackupView(UNREADABLE)
            }
            if (action == null) return@withContext if (saved == null) BackupView(EMPTY) else BackupView(STORED, saved)
            try {
                if (action == HearingBackupAction.RESTORE || action == HearingBackupAction.TRIAL) {
                    val replacing = action == HearingBackupAction.TRIAL
                    val reviewed = previous?.reading
                    val needed = if (replacing) MATCH else DIFFERENT
                    if (saved == null || reviewed == null || previous.status != needed ||
                        previous.saved?.changesFrom(saved)?.isEmpty() != true) return@withContext BackupView(RECHECK)
                    val target = when {
                        BuildConfig.PRIVATE_AUDIOGRAM_TRIAL -> saved.trialTarget(reviewed.profile, replacing)
                        replacing -> null
                        else -> saved
                    } ?: return@withContext BackupView(RECHECK)
                    val result = device.restoreHearingBackup(target, reviewed)
                    return@withContext BackupView(when (result) {
                        HearingRestoreResult.RESTORED -> if (replacing) TRIAL_WRITTEN else RESTORED
                        HearingRestoreResult.RECHECK -> RECHECK
                        HearingRestoreResult.PARTIAL -> PARTIAL
                    }, saved)
                }
                val live = device.readHearingBackup(session, pair) ?: return@withContext BackupView(UNAVAILABLE)
                if (action == HearingBackupAction.SAVE && saved == null) {
                    store.saveNew(pair, live.profile.encode())
                    return@withContext BackupView(SAVED, live.profile, live)
                }
                if (saved == null) return@withContext BackupView(UNREADABLE)
                val status = when {
                    saved.changesFrom(live.profile).isEmpty() -> MATCH
                    BuildConfig.PRIVATE_AUDIOGRAM_TRIAL && saved.trialTarget(live.profile, false) == null -> GUARDED
                    saved.restorableFrom(live.profile) -> DIFFERENT
                    else -> GUARDED
                }
                BackupView(status, saved, live)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                BackupView(if (action == HearingBackupAction.RESTORE || action == HearingBackupAction.TRIAL) PARTIAL else FAILED)
            }
        }
}

@Composable
internal fun HearingBackupSection(viewModel: AppleViewModel, state: AppleState, connected: Boolean) {
    val device = viewModel.hearingBackupDevice
    val pair = remember(device, state.liveFirmwareMetadata, state.controlSession) {
        state.hearingBackupPair(device.macAddress.value)
    }
    if (!connected || pair == null) {
        HearingBackupPanel(UNAVAILABLE) {}
        return
    }
    if (state.hearingRestoreUnconfirmed) {
        HearingBackupPanel(PARTIAL) {}
        return
    }
    if (state.gainSwipeUnconfirmed) {
        HearingBackupPanel(WAIT_FOR_SWIPE) {}
        return
    }
    key(device, pair, state.controlSession) {
        val scope = rememberCoroutineScope()
        val session = remember { BackupSession(device, pair, state.controlSession) }
        var view by remember { mutableStateOf(BackupView(LOADING)) }
        LaunchedEffect(session) { view = session.perform() }
        val visible = view
        // Discard the previous comparison if an editor or another host changes a setting.
        val expected = visible.reading?.profile ?: visible.saved?.takeIf { visible.status == RESTORED }
        LaunchedEffect(expected, state.hearingModes, state.hearingAidData, state.transparencyData, state.controlStates,
            state.requestedControls) {
            if (expected != null && view === visible && !expected.stillMatches(device.state.value)) {
                view = BackupView(STORED, visible.saved)
            }
        }
        val coverage = visible.saved?.let {
            stringResource(when {
                it.hasGainSwipe && it.hasSupport -> R.string.hearing_backup_extra
                it.hasGainSwipe -> R.string.hearing_backup_no_region
                it.hasSupport -> R.string.hearing_backup_no_gain
                else -> R.string.hearing_backup_neither
            })
        }
        val changes = visible.changes.map { change ->
            stringResource(when (change) {
                HearingChange.FITTING -> if (BuildConfig.PRIVATE_AUDIOGRAM_TRIAL && visible.status == DIFFERENT)
                    R.string.hearing_trial_exact else if (visible.reading != null &&
                    visible.saved?.onlyOwnVoiceChangedInFitting(visible.reading.profile) == true)
                    R.string.own_voice_amplification else R.string.hearing_backup_fitting
                HearingChange.TRANSPARENCY -> R.string.hearing_backup_transparency
                HearingChange.ACTIVATION -> R.string.hearing_backup_activation
                HearingChange.SOURCE -> R.string.hearing_backup_source
                HearingChange.DESTINATIONS -> R.string.hearing_backup_outputs
                HearingChange.CURVES -> R.string.hearing_backup_curves
                HearingChange.GAIN_SWIPE -> R.string.hearing_backup_swipe
                HearingChange.SUPPORT -> R.string.hearing_backup_support
            })
        }
        val canTest = BuildConfig.PRIVATE_AUDIOGRAM_TRIAL && visible.status == MATCH &&
            visible.saved?.temporaryAudiogram() != null
        HearingBackupPanel(visible.status, changes, coverage, canTest) { action ->
            if (view === visible && visible.status != BUSY) {
                if (viewModel.hearingEditorsIdle()) {
                    view = BackupView(BUSY)
                    scope.launch { view = session.perform(action, visible) }
                } else view = BackupView(UNAVAILABLE)
            }
        }
    }
}
