/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.screens.apple

import android.content.res.Resources
import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import me.kavishdevar.librepods.R
import me.kavishdevar.librepods.core.bluetooth.aacp.FirmwareOfferOutcome
import me.kavishdevar.librepods.core.bluetooth.aacp.FirmwareOfferResult
import me.kavishdevar.librepods.core.bluetooth.aacp.FirmwareEndpointRecord
import me.kavishdevar.librepods.core.bluetooth.aacp.FirmwareEndpointUpdate
import me.kavishdevar.librepods.core.bluetooth.aacp.FirmwareOperation
import me.kavishdevar.librepods.core.bluetooth.aacp.FirmwareUpdateProgress
import me.kavishdevar.librepods.core.bluetooth.aacp.FirmwareUpdatePhase
import me.kavishdevar.librepods.core.bluetooth.aacp.awaitsCaseVerification
import me.kavishdevar.librepods.core.bluetooth.aacp.canCheckCaseUpdate
import me.kavishdevar.librepods.core.bluetooth.aacp.canRetryCaseUpdate
import me.kavishdevar.librepods.core.bluetooth.aacp.compareActiveBuild
import me.kavishdevar.librepods.core.devices.FirmwareFamily
import me.kavishdevar.librepods.core.devices.AppleMetadata
import me.kavishdevar.librepods.core.devices.FirmwareAsset
import me.kavishdevar.librepods.core.devices.FirmwareCatalog
import me.kavishdevar.librepods.core.devices.FirmwareCheck
import me.kavishdevar.librepods.core.devices.FirmwareStage
import me.kavishdevar.librepods.presentation.components.primitives.StyledList
import me.kavishdevar.librepods.presentation.components.primitives.styledListItem

@Composable
internal fun FirmwareUpdateControls(metadata: AppleMetadata, testOffer: (suspend (FirmwareAsset) -> FirmwareOfferResult?)?,
    endpoints: Map<String, FirmwareEndpointRecord>, endpointReads: StateFlow<Map<String, FirmwareEndpointRecord>>?,
    operation: FirmwareOperation, progress: FirmwareUpdateProgress?,
    readVersions: (() -> Boolean)?, startFailed: Boolean, requestInstall: ((FirmwareInstallRequest) -> Unit)?) {
    val scope = rememberCoroutineScope()
    val resources = LocalResources.current
    var checking by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<FirmwareCheck?>(null) }
    var testing by remember { mutableStateOf(false) }
    var reply by remember { mutableStateOf<String?>(null) }
    val checked = result
    val updating = operation.busy || progress?.reconnecting == true
    val family = FirmwareFamily.forDevice(metadata)
    val asset = (checked as? FirmwareCheck.Matched)?.asset?.takeIf { it.catalogId == family?.catalogId && it.sha256 != null }
    val guide = if (startFailed) R.string.firmware_peer_unavailable
        else firmwareUpdateGuide(operation, progress, endpoints, family)
    val readFromStatus = if (!updating && guide in versionCheckGuides) readVersions else null

    val checkDescription = when {
        checking -> stringResource(R.string.firmware_checking)
        asset != null && family != null && family.components.all { (endpoints[it].compareActiveBuild(asset.build) ?: -1) >= 0 } ->
            stringResource(R.string.firmware_components_current)
        family != null && checked is FirmwareCheck.Matched ->
            stringResource(R.string.firmware_catalog_build, checked.build)
        else -> checked.description(resources)
    }
    if (guide != null) {
        FirmwareUpdateStatus(guide, progress.takeUnless { startFailed }, updating, readFromStatus, !checking && !testing)
        Spacer(Modifier.height(12.dp))
    }
    if (!updating || guide == null) StyledList(title = if (guide == null) stringResource(R.string.firmware_updates) else null,
        description = checkDescription) {
        styledListItem(
            contentText = stringResource(R.string.check_firmware),
            enabled = !checking && !testing && !updating,
            onClick = {
                checking = true
                result = null
                reply = null
                scope.launch {
                    try {
                        result = FirmwareCatalog.check(metadataForFirmwareCheck(metadata, endpointReads, readVersions))
                    } finally { checking = false }
                }
            }
        )
    }
    if (family != null && (readVersions != null || endpoints.isNotEmpty())) {
        Spacer(Modifier.height(12.dp))
        StyledList(title = stringResource(R.string.firmware_components)) {
            for (model in family.components) {
                val label = when (model) {
                    "A3064" -> stringResource(R.string.firmware_earbud, stringResource(R.string.left), model)
                    "A3063" -> stringResource(R.string.firmware_earbud, stringResource(R.string.right), model)
                    family.caseModel -> stringResource(R.string.firmware_case)
                    else -> stringResource(R.string.firmware_earbud_model, model)
                }
                styledListItem(contentText = label,
                    supportingText = endpoints[model].componentStatus(resources), enabled = false)
            }
            if (readVersions != null && readFromStatus == null) styledListItem(
                contentText = stringResource(R.string.firmware_read_versions),
                enabled = !updating && !testing && !checking,
                onClick = { readVersions() })
        }
    }
    if (asset != null && requestInstall != null && !updating)
        FirmwareInstallActions(asset, endpoints, enabled = !testing && !checking, requestInstall = requestInstall)
    val canProbe = !updating && family == FirmwareFamily.PRO_3
    if (canProbe && asset != null && testOffer != null) {
        Spacer(Modifier.height(12.dp))
        val probeDescription = when {
            testing -> stringResource(R.string.firmware_probe_running)
            reply != null -> reply
            else -> stringResource(R.string.firmware_probe_explanation, asset.build)
        }
        StyledList(description = probeDescription) {
            styledListItem(
                contentText = stringResource(R.string.firmware_test_offer),
                enabled = !testing && !checking,
                onClick = {
                    testing = true
                    scope.launch {
                        try { reply = testOffer(asset).description(resources) } finally { testing = false }
                    }
                }
            )
        }
    }
}

@Composable
internal fun FirmwareUpdateStatus(guide: Int, progress: FirmwareUpdateProgress?, updating: Boolean,
    readVersions: (() -> Boolean)? = null, readEnabled: Boolean = true) {
    val title = firmwareStatusTitle(guide, progress)
    val downloadPercent = progress?.downloadPercent?.takeIf { guide == R.string.firmware_downloading && it < 100 }
    val bytesSent = progress?.firmwareBytesSent ?: 0L
    StyledList(title = stringResource(R.string.firmware_status_heading), key = readVersions != null) {
        styledListItem(content = {
            Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(title), style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                if (updating && guide in activeGuides) {
                    if (downloadPercent != null) {
                        LinearProgressIndicator(progress = { downloadPercent / 100f }, modifier = Modifier.fillMaxWidth())
                        Text(stringResource(R.string.firmware_downloaded_percent, downloadPercent),
                            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        if (bytesSent > 0) Text(
                            stringResource(R.string.firmware_transferred_size,
                                Formatter.formatShortFileSize(LocalContext.current, bytesSent)),
                            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                Text(stringResource(guide), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                progress?.signingFailure?.description?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        })
        if (readVersions != null) styledListItem(contentText = stringResource(R.string.firmware_read_versions),
            onClick = { readVersions() }, enabled = readEnabled)
    }
}

private val versionCheckGuides = setOf(R.string.firmware_wait_for_install, R.string.firmware_partial_update,
    R.string.firmware_case_interrupted_at_headers, R.string.firmware_check_before_retry,
    R.string.firmware_transfer_interrupted, R.string.firmware_version_still_old)

private val activeGuides = setOf(R.string.firmware_downloading, R.string.firmware_checking_signing,
    R.string.firmware_reconnecting, R.string.firmware_case_rechecking, R.string.firmware_wait_for_data,
    R.string.firmware_wait_for_case, R.string.firmware_case_offer_accepted, R.string.firmware_case_offer_accepted_can_close,
    R.string.firmware_case_reading_package, R.string.firmware_receiving, R.string.firmware_case_receiving,
    R.string.firmware_getting_ticket, R.string.firmware_case_applying)

private fun firmwareStatusTitle(guide: Int, progress: FirmwareUpdateProgress?): Int = when (guide) {
    R.string.firmware_checking_signing -> R.string.firmware_status_signing_check
    R.string.firmware_downloading -> if (progress?.downloadPercent == 100) R.string.firmware_status_verifying
        else R.string.firmware_status_downloading
    R.string.firmware_reconnecting, R.string.firmware_case_rechecking -> R.string.firmware_status_reconnecting
    R.string.firmware_wait_for_case, R.string.firmware_case_offer_accepted, R.string.firmware_case_offer_accepted_can_close ->
        R.string.firmware_status_preparing_case
    R.string.firmware_wait_for_data -> R.string.firmware_status_waiting
    R.string.firmware_case_reading_package -> R.string.firmware_status_reading_package
    R.string.firmware_receiving, R.string.firmware_case_receiving -> R.string.firmware_status_sending
    R.string.firmware_getting_ticket -> R.string.firmware_status_getting_ticket
    R.string.firmware_case_applying -> R.string.firmware_status_applying
    R.string.firmware_wait_for_install, R.string.firmware_partial_update, R.string.firmware_version_still_old ->
        R.string.firmware_status_awaiting_version
    R.string.firmware_case_confirmed, R.string.firmware_all_confirmed -> R.string.firmware_status_complete
    else -> R.string.firmware_status_needs_attention
}

internal data class FirmwareInstallRequest(val asset: FirmwareAsset, val caseOnly: Boolean, val explicitCaseRetry: Boolean = false)

@Composable
private fun FirmwareInstallActions(asset: FirmwareAsset, endpoints: Map<String, FirmwareEndpointRecord>,
    enabled: Boolean, requestInstall: (FirmwareInstallRequest) -> Unit) {
    val family = FirmwareFamily.fromCatalog(asset.catalogId) ?: return
    val case = endpoints[family.caseModel]
    val casePending = case.awaitsCaseVerification(asset.build)
    val needsBuds = endpoints.needsFirmware(asset.build, caseOnly = false, family = family)
    val needsCase = endpoints.needsFirmware(asset.build, caseOnly = true, explicitCaseRetry = casePending, family = family)
    if (!needsBuds && !needsCase) return

    Spacer(Modifier.height(12.dp))
    StyledList {
        if (needsBuds) styledListItem(contentText = stringResource(R.string.firmware_install, asset.build),
            supportingText = when {
                casePending -> stringResource(R.string.firmware_pending_case_buds_only)
                family != FirmwareFamily.PRO_3 -> stringResource(R.string.firmware_model_preview)
                else -> null
            },
            enabled = enabled, onClick = { requestInstall(FirmwareInstallRequest(asset, caseOnly = false)) })
        if (needsCase) {
            val label = when {
                casePending -> R.string.firmware_retry_case
                case.compareActiveBuild(asset.build) == null -> R.string.firmware_check_install_case
                else -> R.string.firmware_install_case
            }
            val supporting = when (label) {
                R.string.firmware_retry_case -> R.string.firmware_case_retry_after_read
                R.string.firmware_check_install_case -> R.string.firmware_case_check_first
                else -> R.string.firmware_case_experimental
            }
            styledListItem(contentText = stringResource(label), supportingText = stringResource(supporting),
                enabled = enabled, onClick = { requestInstall(FirmwareInstallRequest(asset, caseOnly = true, explicitCaseRetry = casePending)) })
        }
    }
}

internal suspend fun metadataForFirmwareCheck(
    metadata: AppleMetadata,
    endpointReads: StateFlow<Map<String, FirmwareEndpointRecord>>?,
    readVersions: (() -> Boolean)?,
): AppleMetadata {
    if (endpointReads == null) return metadata
    val budModels = FirmwareFamily.forDevice(metadata)?.budModels ?: return metadata
    val matchingModels = if (metadata.modelNumber in budModels) listOf(metadata.modelNumber) else budModels
    fun installed(records: Map<String, FirmwareEndpointRecord>) = matchingModels.firstNotNullOfOrNull {
        records[it]?.takeIf { record -> record.fresh }?.active
    }

    val existing = installed(endpointReads.value)
    val requested = readVersions?.invoke() == true
    val active = existing ?: installed(endpointReads.value) ?: if (requested) {
        withTimeoutOrNull(7_000) { endpointReads.mapNotNull(::installed).first() }
    } else null
    return active?.let { metadata.copy(version3 = it) } ?: metadata
}

internal fun Map<String, FirmwareEndpointRecord>.needsFirmware(
    build: String, caseOnly: Boolean, explicitCaseRetry: Boolean = false,
    family: FirmwareFamily = FirmwareFamily.PRO_3,
): Boolean {
    val case = this[family.caseModel]
    return when {
        explicitCaseRetry -> caseOnly && case.canRetryCaseUpdate(build)
        caseOnly -> !case.awaitsCaseVerification(build) && case.canCheckCaseUpdate(build)
        else -> family.budModels.any { (this[it].compareActiveBuild(build) ?: 0) < 0 }
    }
}

private val FirmwareEndpointUpdate.awaitingReadback get() = phase == FirmwareUpdatePhase.ACCEPTED ||
    (phase == FirmwareUpdatePhase.DEFERRED && (flags == 3 || flags == 6))

internal fun firmwareUpdateGuide(operation: FirmwareOperation, progress: FirmwareUpdateProgress?,
    records: Map<String, FirmwareEndpointRecord>, family: FirmwareFamily? = progress?.family ?: FirmwareFamily.PRO_3): Int? {
    if (family == null || (progress != null && progress.family != family)) return null
    if (progress?.reconnecting == true) return R.string.firmware_reconnecting
    val resumed = (progress?.resumeAttempts ?: 0) > 0
    preparationGuide(operation, progress?.signingFailure?.stage, resumed)?.let { return it }
    if (progress == null) return when (operation) {
        FirmwareOperation.INTERRUPTED -> R.string.firmware_transfer_interrupted
        FirmwareOperation.SERVING -> R.string.firmware_wait_for_data
        else -> records[family.caseModel].caseReadbackGuide()
    }
    return transferGuide(operation, progress, records)
}

private fun transferGuide(operation: FirmwareOperation, progress: FirmwareUpdateProgress,
    records: Map<String, FirmwareEndpointRecord>): Int? {
    val family = progress.family
    val targets = if (progress.caseOnly) listOf(family.caseModel) else family.components.toList()
    if (targets.all { model -> records[model]?.fresh == true && records[model]?.active == progress.build })
        return if (progress.caseOnly) R.string.firmware_case_confirmed else R.string.firmware_all_confirmed
    if (targets.all { (records[it].compareActiveBuild(progress.build) ?: -1) >= 0 }) return null
    return if (operation == FirmwareOperation.SERVING) progress.servingGuide()
        else progress.afterTransferGuide(operation, targets, records)
            ?: records[family.caseModel].caseReadbackGuide()
}

private fun FirmwareEndpointRecord?.caseReadbackGuide(): Int? {
    val build = this?.target ?: return null
    return when {
        confirmed && fresh -> R.string.firmware_case_confirmed
        canRetryCaseUpdate(build) -> R.string.firmware_version_still_old
        awaitsCaseVerification(build) -> R.string.firmware_wait_for_install
        else -> null
    }
}

private fun preparationGuide(operation: FirmwareOperation, failedSigningStage: FirmwareStage?, resumed: Boolean): Int? = when {
    operation == FirmwareOperation.CHECKING_SIGNING ->
        if (resumed) R.string.firmware_reconnecting else R.string.firmware_checking_signing
    failedSigningStage == FirmwareStage.SIGNING_CHECK -> R.string.firmware_signing_check_failed
    failedSigningStage != null -> R.string.firmware_signing_ticket_failed
    operation == FirmwareOperation.DOWNLOADING ->
        if (resumed) R.string.firmware_reconnecting else R.string.firmware_downloading
    operation == FirmwareOperation.UNAVAILABLE -> R.string.firmware_prepare_failed
    else -> null
}

private fun FirmwareUpdateProgress.servingGuide(): Int = when {
    caseOnly -> caseServingGuide()
    endpoints[family.caseModel]?.phase == FirmwareUpdatePhase.PERSONALIZING -> R.string.firmware_getting_ticket
    firmwareDataSent -> R.string.firmware_receiving
    else -> R.string.firmware_wait_for_data
}

private fun FirmwareUpdateProgress.caseServingGuide(): Int {
    val caseUpdate = endpoints[family.caseModel]
    val canCloseLid = resumeAttempts == 0 && caseUpdate?.phase in waitingForCaseData
    return when {
        caseUpdate?.awaitingReadback == true -> R.string.firmware_wait_for_install
        caseUpdate?.phase == FirmwareUpdatePhase.APPLYING -> R.string.firmware_case_applying
        caseUpdate?.phase == FirmwareUpdatePhase.PERSONALIZING -> R.string.firmware_getting_ticket
        caseUpdate?.phase == FirmwareUpdatePhase.INTERRUPTED -> R.string.firmware_case_rechecking
        firmwareDataSent -> R.string.firmware_case_receiving
        firmwareRangeSent -> R.string.firmware_case_reading_package
        canCloseLid && firmwareOfferAcknowledged -> R.string.firmware_case_offer_accepted_can_close
        canCloseLid -> R.string.firmware_wait_for_case
        firmwareOfferAcknowledged -> R.string.firmware_case_offer_accepted
        else -> R.string.firmware_wait_for_data
    }
}

private val waitingForCaseData = setOf(null, FirmwareUpdatePhase.DISCOVERED, FirmwareUpdatePhase.OFFERED)

private val FirmwareEndpointUpdate.needsCheckBeforeRetry get() = when (phase) {
    FirmwareUpdatePhase.FAILED, FirmwareUpdatePhase.DECLINED -> true
    FirmwareUpdatePhase.DEFERRED -> flags == null && finishedForThisAttempt
    else -> false
}

private fun FirmwareUpdateProgress.afterTransferGuide(operation: FirmwareOperation, targets: List<String>,
    records: Map<String, FirmwareEndpointRecord>): Int? {
    val unresolved = targets.filter { (records[it].compareActiveBuild(build) ?: -1) < 0 }
    val updates = unresolved.mapNotNull(endpoints::get)
    if (updates.any { it.needsCheckBeforeRetry }) return R.string.firmware_check_before_retry
    val hasApplyReply = targets.any { model ->
        endpoints[model]?.awaitingReadback == true && (records[model].compareActiveBuild(build) ?: 0) <= 0
    }
    if (hasApplyReply) {
        val allAnswered = unresolved.all { endpoints[it]?.awaitingReadback == true }
        if (caseOnly && records[family.caseModel].canRetryCaseUpdate(build)) return R.string.firmware_version_still_old
        return if (allAnswered) R.string.firmware_wait_for_install else R.string.firmware_partial_update
    }
    if (operation == FirmwareOperation.INTERRUPTED) return when {
        updates.any { it.phase == FirmwareUpdatePhase.APPLYING } -> R.string.firmware_check_before_retry
        caseOnly && !firmwareDataSent && firmwareRangeSent -> R.string.firmware_case_interrupted_at_headers
        !firmwareDataSent -> R.string.firmware_interrupted_before_data
        else -> R.string.firmware_transfer_interrupted
    }
    return null
}

private fun FirmwareEndpointRecord?.componentStatus(r: Resources): String {
    if (this == null) return r.getString(R.string.firmware_waiting_for_version)
    val build = active ?: r.getString(R.string.firmware_waiting_for_version)
    val status = when {
        interrupted || phase == FirmwareUpdatePhase.INTERRUPTED -> R.string.firmware_component_interrupted
        confirmed && fresh -> R.string.firmware_confirmed
        phase == FirmwareUpdatePhase.ACCEPTED -> R.string.firmware_accepted
        phase == FirmwareUpdatePhase.DEFERRED && flags in setOf(3, 6) -> R.string.firmware_deferred
        phase == FirmwareUpdatePhase.DEFERRED -> R.string.firmware_check_before_retry
        phase == FirmwareUpdatePhase.DECLINED -> R.string.firmware_declined
        phase == FirmwareUpdatePhase.FAILED -> R.string.firmware_failed
        phase == FirmwareUpdatePhase.OFFERED -> R.string.firmware_offered
        phase == FirmwareUpdatePhase.TRANSFERRING -> R.string.firmware_transferring
        phase == FirmwareUpdatePhase.PERSONALIZING -> R.string.firmware_personalizing
        phase == FirmwareUpdatePhase.APPLYING -> R.string.firmware_applying
        !fresh -> R.string.firmware_last_read
        else -> return build
    }
    return r.getString(R.string.firmware_component_status, build, r.getString(status))
}

private fun FirmwareCheck?.description(r: Resources): String = when (this) {
    is FirmwareCheck.Available -> r.getString(R.string.firmware_available, build, installed)
    is FirmwareCheck.NoNewer -> if (installed == build) r.getString(R.string.firmware_current, installed)
        else r.getString(R.string.firmware_ahead, installed, build)
    FirmwareCheck.Unsupported -> r.getString(R.string.firmware_unsupported)
    FirmwareCheck.UnknownInstalled -> r.getString(R.string.firmware_version_unknown)
    FirmwareCheck.Unavailable -> r.getString(R.string.firmware_catalog_unavailable)
    null -> r.getString(R.string.firmware_check_explanation)
}

private fun FirmwareOfferResult?.description(r: Resources): String {
    if (this == null) return r.getString(R.string.firmware_prepare_failed)
    val message = when (outcome) {
        FirmwareOfferOutcome.UNAVAILABLE -> R.string.firmware_peer_unavailable
        FirmwareOfferOutcome.BUSY -> R.string.firmware_probe_busy
        FirmwareOfferOutcome.INCOMPATIBLE -> R.string.firmware_peer_incompatible
        FirmwareOfferOutcome.DOWNGRADE -> R.string.firmware_probe_older
        FirmwareOfferOutcome.TIMEOUT -> if (offerSent) R.string.firmware_probe_timeout else R.string.firmware_probe_handshake_timeout
        FirmwareOfferOutcome.ACKNOWLEDGED -> R.string.firmware_probe_ack
        FirmwareOfferOutcome.DATA_REQUESTED -> R.string.firmware_probe_request
        FirmwareOfferOutcome.PROCESSED -> when (processingFlags?.and(0xff)) {
            2 -> R.string.firmware_probe_declined
            3 -> R.string.firmware_probe_abandoned
            else -> R.string.firmware_probe_status
        }
    }
    val response = if (outcome == FirmwareOfferOutcome.PROCESSED)
        r.getString(message, processingFlags ?: 0) else r.getString(message)
    return when {
        withdrawn -> r.getString(R.string.firmware_offer_withdrawn, response)
        offerSent -> r.getString(R.string.firmware_withdrawal_unconfirmed, response)
        else -> response
    }
}
