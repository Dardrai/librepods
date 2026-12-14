/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.screens.apple

import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.SoundEffectOnInteraction
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.att.types.HearingDiagnosticHistory
import me.kavishdevar.librepods.core.bluetooth.att.types.VentSelection
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.AppleState
import me.kavishdevar.librepods.core.devices.hearingBackupPair
import me.kavishdevar.librepods.core.devices.readSavedHearingDiagnostics
import me.kavishdevar.librepods.presentation.components.primitives.StyledList
import me.kavishdevar.librepods.presentation.components.primitives.StyledListItemOrientation
import me.kavishdevar.librepods.presentation.components.primitives.styledListItem
import me.kavishdevar.librepods.presentation.viewmodel.AppleViewModel
import me.kavishdevar.librepods.utils.HearingDiagnosticStore
import java.time.Instant

internal sealed interface DiagnosticView {
    object Idle : DiagnosticView
    object Busy : DiagnosticView
    object Unavailable : DiagnosticView
    object StorageError : DiagnosticView
    data class Invalid(val left: Int, val right: Int) : DiagnosticView
    data class Result(val history: HearingDiagnosticHistory) : DiagnosticView
}

private suspend fun AppleDevice.loadDiagnostics(session: Long, pair: String): DiagnosticView =
    withContext(Dispatchers.IO) {
        val record = try {
            readSavedHearingDiagnostics(session, pair)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: return@withContext DiagnosticView.Unavailable
        val history = try {
            HearingDiagnosticStore(context.noBackupFilesDir).observe(pair, record, Instant.now())
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return@withContext DiagnosticView.StorageError
        }
        if (history != null) DiagnosticView.Result(history)
        else DiagnosticView.Invalid(record.left.measurementStatus, record.right.measurementStatus)
    }

@Composable
internal fun HearingDiagnosticsSection(viewModel: AppleViewModel, state: AppleState) {
    val device = viewModel.hearingBackupDevice
    val address = device.macAddress.value
    val pair = remember(address, state.liveFirmwareMetadata, state.controlSession) {
        state.hearingBackupPair(address)
    } ?: return
    key(device, pair, state.controlSession, state.stemOwnerGeneration, state.budRoleRaw.firstOrNull()) {
        val scope = rememberCoroutineScope()
        var view by remember { mutableStateOf<DiagnosticView>(DiagnosticView.Idle) }
        HearingDiagnosticsPanel(view) {
            if (view != DiagnosticView.Busy) {
                if (viewModel.hearingEditorsIdle()) {
                    view = DiagnosticView.Busy
                    scope.launch { view = device.loadDiagnostics(state.controlSession, pair) }
                } else view = DiagnosticView.Unavailable
            }
        }
    }
}

@Composable
internal fun HearingDiagnosticsPanel(view: DiagnosticView, onRead: () -> Unit) {
    val message = when (view) {
        DiagnosticView.Idle -> null
        DiagnosticView.Busy -> R.string.vent_busy
        DiagnosticView.Unavailable -> R.string.vent_unavailable
        DiagnosticView.StorageError -> R.string.vent_storage
        is DiagnosticView.Invalid -> R.string.vent_invalid
        is DiagnosticView.Result -> when (view.history.estimate) {
            VentSelection.NORMAL -> R.string.vent_normal
            VentSelection.LEFT -> R.string.vent_left
            VentSelection.RIGHT -> R.string.vent_right
            VentSelection.BOTH -> R.string.vent_both
            VentSelection.INSUFFICIENT -> R.string.vent_incomplete
            VentSelection.BLOCKED -> R.string.vent_blocked
        }
    }
    val details = when (view) {
        is DiagnosticView.Invalid -> stringResource(R.string.vent_flags, view.left, view.right)
        is DiagnosticView.Result -> with(view.history) {
            val counts = stringResource(R.string.vent_counts, updates, left.rearVent, right.rearVent)
            if (needsRetest) counts + "\n" + stringResource(R.string.vent_retest) else counts
        }
        else -> null
    }
    SoundEffectOnInteraction(enabled = false) {
        StyledList(title = stringResource(R.string.vent_title), description = stringResource(R.string.vent_detail),
            key = view) {
            if (message != null) styledListItem(
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                contentText = stringResource(message),
                supportingText = details,
                orientation = StyledListItemOrientation.Vertical,
            )
            if (view != DiagnosticView.Busy)
                styledListItem(contentText = stringResource(R.string.vent_read), onClick = onRead)
        }
    }
}
