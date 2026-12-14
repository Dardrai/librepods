/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.screens.apple

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.devices.Battery
import me.kavishdevar.librepods.core.devices.ChargeToFullOutcome
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.core.devices.chargeToFullAvailability
import me.kavishdevar.librepods.core.devices.liveChargeLimit
import me.kavishdevar.librepods.core.devices.recentReadings
import me.kavishdevar.librepods.core.devices.supportsChargeToFull
import me.kavishdevar.librepods.presentation.viewmodel.AppleViewModel

@Composable
internal fun BatteryHealthRoute(viewModel: AppleViewModel, navigateBack: (() -> Unit)?) {
    val uiState by viewModel.uiState.collectAsState()
    val connection by viewModel.connectionState.collectAsState()
    val requesting by viewModel.requestingFullCharge.collectAsState()
    val failure by viewModel.fullChargeFailure.collectAsState()
    val request by viewModel.fullChargeRequest.collectAsState()
    val state = uiState.state
    val settings = uiState.settings
    val observations by viewModel.chargeObservations.collectAsState(initial = state.battery)
    var now by remember(request, observations) { mutableLongStateOf(System.currentTimeMillis()) }
    val expiresAt = request?.expiresAtSeconds?.takeIf { it > now / 1000 }
    val readings = request?.recentReadings(observations, now).orEmpty()
    // Wake at the next visible expiry. This timer never polls the earbuds.
    LaunchedEffect(request, observations, now) {
        val end = expiresAt?.times(1000) ?: return@LaunchedEffect
        val staleAt = readings.minOfOrNull { (it.battery.observedAt ?: now) + Battery.LIVE_WINDOW_MS }
        delay((minOf(end, staleAt ?: end) - now).coerceIn(1L, 60_000L))
        now = System.currentTimeMillis()
    }
    LaunchedEffect(viewModel, connection, state.controlSession, state.liveFirmwareMetadata) {
        if (connection == ConnectionState.CONNECTED) viewModel.refreshChargingReport()
    }
    val chargeLimit = ControlCommandIdentifier.DYNAMIC_END_OF_CHARGE
    val connected = connection == ConnectionState.CONNECTED
    val updating = connected && chargeLimit in state.requestedControls
    val chargeAction = if ((state.liveFirmwareMetadata ?: uiState.metadata).supportsChargeToFull) {
        ChargeToFullUiState(
            unavailableReason = if (!connected) ChargeToFullOutcome.NOT_READY else chargeToFullAvailability(state),
            requesting = requesting,
            requestedUntilSeconds = expiresAt,
            readings = readings,
            failure = failure?.forSession(state.controlSession),
        )
    } else null
    BatteryHealthScreen(health = state.batteryHealth, battery = observations, onBack = navigateBack) {
        ChargingSettings(
            optimizedCharge = state.liveChargeLimit.takeIf { connected },
            optimizedChargeEnabled = connected && !requesting,
            updatingChargeLimit = updating,
            onOptimizedChargeChanged = { viewModel.setControlCommand(chargeLimit, it) },
            cacheDisconnectedBattery = settings.cacheDisconnectedComponentBattery,
            onCacheDisconnectedBatteryChanged = { enabled ->
                viewModel.updateSettings { it.copy(cacheDisconnectedComponentBattery = enabled) }
            },
            chargeToFull = chargeAction,
            onChargeToFull = viewModel::requestChargeToFull,
        )
    }
}
