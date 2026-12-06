/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import me.kavishdevar.librepods.core.devices.FirmwareAsset
import me.kavishdevar.librepods.core.devices.FirmwareCatalog
import me.kavishdevar.librepods.core.devices.FirmwareFailure

fun FirmwareEndpointRecord?.compareActiveBuild(build: String): Int? =
    this?.takeIf { it.fresh }?.active?.let { FirmwareCatalog.compareBuilds("A3064", it, build) }

/** The sleeping case can report its version during a case-only session. */
fun FirmwareEndpointRecord?.canCheckCaseUpdate(build: String): Boolean {
    val lastBuild = this?.active ?: return true
    val comparison = FirmwareCatalog.compareBuilds("A3064", lastBuild, build) ?: return true
    return comparison < 0
}

fun FirmwareEndpointRecord?.awaitsCaseVerification(build: String): Boolean =
    this != null && target == build && active != build && when (phase) {
        FirmwareUpdatePhase.APPLYING, FirmwareUpdatePhase.ACCEPTED -> true
        FirmwareUpdatePhase.DEFERRED -> flags == 3 || flags == 6
        else -> false
    }

fun FirmwareEndpointRecord?.canRetryCaseUpdate(build: String): Boolean =
    awaitsCaseVerification(build) && compareActiveBuild(build)?.let { it < 0 } == true

/** Authorization belongs to one pair and target. Component model numbers survive a primary change. */
data class RequestedUpdate(
    val asset: FirmwareAsset, val caseOnly: Boolean, val completedModels: Set<String> = emptySet(),
) {
    val pending get() = if (caseOnly) "A3122" !in completedModels else !completedModels.containsAll(components)
    fun targets(model: String) = model in components && (!caseOnly || model == "A3122")
    fun canReconnect(attempts: Int) = pending && attempts < MAX_RECONNECTS

    fun excludingPendingCase(record: FirmwareEndpointRecord?): RequestedUpdate =
        if (!caseOnly && record.awaitsCaseVerification(asset.build)) copy(completedModels = completedModels + "A3122") else this

    fun observed(endpoint: FirmwareEndpointUpdate): RequestedUpdate =
        if (targets(endpoint.model) && endpoint.finishedForThisAttempt)
            copy(completedModels = completedModels + endpoint.model) else this

    companion object {
        const val MAX_RECONNECTS = 3
        private val components = setOf("A3063", "A3064", "A3122")
    }
}

/** Evidence from this install attempt only. Installed versions are independently read from the device. */
data class FirmwareUpdateProgress(
    val build: String, val caseOnly: Boolean, val firmwareDataSent: Boolean = false,
    val reconnecting: Boolean = false, val resumeAttempts: Int = 0,
    val endpoints: Map<String, FirmwareEndpointUpdate> = emptyMap(),
    val firmwareOfferAcknowledged: Boolean = false, val firmwareRangeSent: Boolean = false,
    val signingFailure: FirmwareFailure? = null,
    val downloadPercent: Int? = null, val firmwareBytesSent: Long = 0,
) {
    internal fun observed(update: FirmwareEndpointUpdate): FirmwareUpdateProgress {
        val previous = endpoints[update.model]
        // A local interruption after Apply must preserve the outstanding device result.
        val keep = previous?.finishedForThisAttempt == true && !update.finishedForThisAttempt
        return copy(firmwareDataSent = firmwareDataSent || update.firmwareDataSent,
            firmwareOfferAcknowledged = firmwareOfferAcknowledged || update.firmwareOfferAcknowledged,
            firmwareRangeSent = firmwareRangeSent || update.firmwareRangeSent,
            endpoints = if (keep) endpoints else endpoints + (update.model to update))
    }
}
