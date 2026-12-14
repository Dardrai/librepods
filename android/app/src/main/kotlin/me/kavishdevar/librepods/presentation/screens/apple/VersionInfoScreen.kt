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

package me.kavishdevar.librepods.presentation.screens.apple

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.activity.compose.BackHandler
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import kotlinx.coroutines.flow.StateFlow
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.aacp.FirmwareOfferResult
import me.kavishdevar.librepods.core.bluetooth.aacp.FirmwareEndpointRecord
import me.kavishdevar.librepods.core.bluetooth.aacp.FirmwareOperation
import me.kavishdevar.librepods.core.bluetooth.aacp.FirmwareUpdateProgress
import me.kavishdevar.librepods.core.devices.AppleMetadata
import me.kavishdevar.librepods.core.devices.ConnectionState
import me.kavishdevar.librepods.core.devices.FirmwareAsset
import me.kavishdevar.librepods.core.devices.FirmwareFamily
import me.kavishdevar.librepods.presentation.components.primitives.StyledList
import me.kavishdevar.librepods.presentation.components.primitives.styledListItem
import me.kavishdevar.librepods.presentation.components.primitives.StyledScaffold
import me.kavishdevar.librepods.presentation.components.primitives.StyledConfirmationDialog
import me.kavishdevar.librepods.presentation.utils.LocalDebugMode
import me.kavishdevar.librepods.presentation.viewmodel.AppleViewModel

@Composable
fun VersionScreen(
    viewModel: AppleViewModel,
    navigateBack: (() -> Unit)?
) {
    val uiState by viewModel.uiState.collectAsState()

    val connection by viewModel.connectionState.collectAsState()
    val operation by viewModel.firmwareOperation.collectAsState()
    val progress by viewModel.firmwareProgress.collectAsState()
    val connected = connection == ConnectionState.CONNECTED
    key(viewModel) {
        VersionContent(uiState.metadata, navigateBack,
            if (connected && LocalDebugMode.current) viewModel::testFirmwareOffer else null, viewModel.firmwareEndpoints, operation,
            if (connected) viewModel::startFirmwareUpdate else null,
            if (connected) viewModel::readFirmwareVersions else null, progress) {
            if (connected && uiState.metadata.model == uiState.state.liveFirmwareMetadata?.model)
                HearingDiagnosticsSection(viewModel, uiState.state, showEstimate = false)
        }
    }
}

@Composable
internal fun VersionContent(metadata: AppleMetadata, navigateBack: (() -> Unit)?,
    testOffer: (suspend (FirmwareAsset) -> FirmwareOfferResult?)? = null,
    endpointReads: StateFlow<Map<String, FirmwareEndpointRecord>>? = null,
    operation: FirmwareOperation = FirmwareOperation.IDLE,
    install: ((FirmwareAsset, Boolean, Boolean) -> Boolean)? = null, readVersions: (() -> Boolean)? = null,
    progress: FirmwareUpdateProgress? = null, savedDiagnostics: @Composable () -> Unit = {}) {
    val backdrop = rememberLayerBackdrop()
    val endpoints = endpointReads?.collectAsState()?.value.orEmpty()
    val busy = operation.busy || progress?.reconnecting == true
    var pending by remember(metadata.modelNumber, metadata.serialNumber, install != null, busy) {
        mutableStateOf<FirmwareInstallRequest?>(null)
    }
    var startFailed by remember(metadata.modelNumber, metadata.serialNumber) { mutableStateOf(false) }

    Box(Modifier.fillMaxSize()) {
        StyledScaffold(
            modifier = Modifier.layerBackdrop(backdrop),
            title = stringResource(R.string.firmware_update_status),
            navigateBack = navigateBack
        ) { topPadding, bottomPadding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp)
            ) {
                Spacer(modifier = Modifier.height(topPadding))
                StyledList {
                    styledListItem(contentText = stringResource(R.string.firmware_reported),
                        supportingText = metadata.publicFirmware ?: stringResource(R.string.firmware_not_seen), enabled = false)
                    if (LocalDebugMode.current) {
                        for ((index, raw) in listOf(metadata.version1, metadata.version2, metadata.version3).withIndex()) {
                            if (raw.isNotEmpty()) styledListItem(contentText = stringResource(R.string.firmware_raw_version, index + 1),
                                supportingText = raw, enabled = false)
                        }
                    }
                }
                Spacer(modifier = Modifier.height(16.dp))
                key(metadata.modelNumber, metadata.serialNumber, install != null) {
                    FirmwareUpdateControls(metadata, testOffer, endpoints, endpointReads, operation, progress, readVersions,
                        startFailed, if (install == null) null else { request ->
                            startFailed = false
                            pending = request
                        })
                }
                if (!busy && pending == null) savedDiagnostics()
                Spacer(modifier = Modifier.height(bottomPadding))
            }
        }
        pending?.let { (asset, caseOnly, explicitCaseRetry) ->
            val family = FirmwareFamily.forDevice(metadata)?.takeIf {
                asset.catalogId == it.catalogId && endpoints.needsFirmware(asset.build, caseOnly, explicitCaseRetry, it)
            }
            if (install == null || busy || family == null) {
                LaunchedEffect(pending) { pending = null }
            } else {
                BackHandler { pending = null }
                val title = when {
                    explicitCaseRetry -> R.string.firmware_retry_case_title
                    caseOnly -> R.string.firmware_install_case_title
                    else -> R.string.firmware_install
                }
                val confirm = when {
                    explicitCaseRetry -> R.string.firmware_retry_case
                    caseOnly -> R.string.firmware_update_case
                    else -> R.string.firmware_confirm_install
                }
                val setup = stringResource(if (family.requiresCaseSigning) R.string.firmware_install_description
                    else R.string.firmware_embedded_case_description)
                StyledConfirmationDialog(
                    showDialog = remember { mutableStateOf(true) },
                    title = stringResource(title, asset.build),
                    message = if (explicitCaseRetry) stringResource(R.string.firmware_case_retry_after_read) + "\n\n" + setup else setup,
                    confirmText = stringResource(confirm),
                    dismissText = stringResource(R.string.cancel),
                    onDismiss = { pending = null },
                    onConfirm = {
                        pending = null
                        startFailed = !install(asset, caseOnly, explicitCaseRetry)
                    },
                    backdrop = backdrop)
            }
        }
    }
}
