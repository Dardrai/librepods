/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import android.content.Context
import androidx.core.content.edit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.core.devices.FirmwareCatalog
import me.kavishdevar.librepods.core.devices.FirmwareFamily
import java.util.Locale

data class FirmwareEndpointRecord(
    val active: String? = null,
    val staged: String? = null,
    val target: String? = null,
    val phase: FirmwareUpdatePhase = FirmwareUpdatePhase.DISCOVERED,
    val flags: Int? = null,
    val fresh: Boolean = false,
    val interrupted: Boolean = false,
) {
    val confirmed: Boolean get() = target != null && target == active && phase == FirmwareUpdatePhase.UP_TO_DATE

    internal fun disconnected() = copy(fresh = false, interrupted = phase in transferPhases || phase == FirmwareUpdatePhase.INTERRUPTED)

    internal fun versionRead(model: String, active: String, staged: String?): FirmwareEndpointRecord {
        val next = copy(active = active, staged = staged, fresh = true)
        return when {
            active == target -> next.copy(phase = FirmwareUpdatePhase.UP_TO_DATE, flags = null, interrupted = false)
            phase == FirmwareUpdatePhase.UP_TO_DATE ||
                (target != null && (FirmwareCatalog.compareBuilds(model, active, target) ?: 0) > 0) ->
                next.copy(phase = FirmwareUpdatePhase.DISCOVERED, target = null, flags = null, interrupted = false)
            else -> next
        }
    }

    internal fun observed(update: FirmwareEndpointUpdate, build: String?): FirmwareEndpointRecord {
        // Only discovery and comparison carry freshly read versions. Transfer events repeat the pre-offer snapshot.
        if (update.phase == FirmwareUpdatePhase.DISCOVERED || update.phase == FirmwareUpdatePhase.UP_TO_DATE) {
            val version = update.active ?: return copy(fresh = false)
            val read = versionRead(update.model, version, update.staged)
            return if (update.phase == FirmwareUpdatePhase.UP_TO_DATE && version == build)
                read.copy(target = build, phase = FirmwareUpdatePhase.UP_TO_DATE, flags = null, interrupted = false)
            else read
        }
        if (phase == FirmwareUpdatePhase.APPLYING && update.phase == FirmwareUpdatePhase.INTERRUPTED)
            return copy(interrupted = true)
        val awaitingApplyReadback = update.phase == FirmwareUpdatePhase.APPLYING ||
            update.phase == FirmwareUpdatePhase.ACCEPTED ||
            (update.phase == FirmwareUpdatePhase.DEFERRED && update.flags in setOf(3, 6))
        return copy(phase = update.phase, target = build ?: target, flags = update.flags,
            fresh = fresh && (update.model !in caseModels || !awaitingApplyReadback),
            interrupted = update.phase == FirmwareUpdatePhase.INTERRUPTED)
    }
}

private val transferPhases = setOf(FirmwareUpdatePhase.OFFERED, FirmwareUpdatePhase.TRANSFERRING,
    FirmwareUpdatePhase.PERSONALIZING, FirmwareUpdatePhase.APPLYING)
private val supportedModels = FirmwareFamily.entries.flatMap { it.components }.toSet()
private val caseModels = FirmwareFamily.entries.map { it.caseModel }.toSet()

internal fun CaseInfoReport.isPro3Case() = vendor == 0x004c && vendorSource == 1 && product == 0x000c3202u

internal fun CaseInfoReport.pro3Build(): String? {
    if (!isPro3Case()) return null
    // Tahoe bluetoothd (25G342) formats the v3 CaseInfoVersion from the case's own split fields.
    val major = ((version shr 8).toInt() and 0xffff) / 10
    val branch = (((version shr 32).toInt() and 0xfff0) or ((version shr 4).toInt() and 0xf))
    val build = (((version shr 20).toInt() and 0xfff0) or (version.toInt() and 0xf))
    val suffix = (version shr 48).toInt()
    // Pro 3 shipped on 8A. Leave malformed and reserved encodings to a direct UARP read.
    if (major < 8 || build == 0) return null
    if (branch !in 0..25 || suffix !in 0..26) return null
    val release = "$major${'A' + branch}$build"
    return if (suffix == 0) release else release + ('a' + suffix - 1)
}

/** Key by the bonded Classic address and model. UARP endpoint IDs can change when a different bud becomes primary. */
class FirmwareUpdateHistory(context: Context, address: String) {
    private val addressKey = runCatching { MacAddress(address.uppercase(Locale.ROOT)).value }.getOrNull()
        ?.takeUnless { it == "00:00:00:00:00:00" || it == "FF:FF:FF:FF:FF:FF" || it == "02:00:00:00:00:00" }
    private val preferences by lazy { context.applicationContext.getSharedPreferences("firmware-update-history", Context.MODE_PRIVATE) }
    private val state by lazy {
        MutableStateFlow(if (addressKey == null) emptyMap() else
            supportedModels.mapNotNull { model -> load(model)?.let { model to it } }.toMap())
    }
    val endpoints: StateFlow<Map<String, FirmwareEndpointRecord>> by lazy { state.asStateFlow() }
    private enum class CaseSource { FORWARDED, DIRECT, LAST_DIRECT }
    private var caseSource = CaseSource.FORWARDED
    val hasPendingVerification: Boolean get() = state.value.values.any { it.target != null && !it.confirmed &&
        (it.phase in transferPhases || it.phase == FirmwareUpdatePhase.ACCEPTED || it.phase == FirmwareUpdatePhase.DEFERRED) }

    @Synchronized fun observe(update: FirmwareEndpointUpdate, target: String? = null) {
        if (addressKey == null || update.model !in supportedModels) return
        if (update.model == "A3122" && update.phase == FirmwareUpdatePhase.DISCOVERED)
            caseSource = CaseSource.DIRECT
        val old = state.value[update.model] ?: FirmwareEndpointRecord()
        save(update.model, old.observed(update, target))
    }

    /** Called only for a newly received packet on the current paired transport. Case-info carries no staged version. */
    @Synchronized fun observeCase(report: CaseInfoReport) {
        if (addressKey == null || caseSource == CaseSource.DIRECT || !report.isPro3Case()) return
        val old = state.value["A3122"]
        val version = report.pro3Build()
        if (keepCaseHistory(old, version)) return
        if (version != null) {
            val staged = old?.takeIf { it.active == version }?.staged
            save("A3122", (old ?: FirmwareEndpointRecord()).versionRead("A3122", version, staged))
        } else if (old?.fresh == true) {
            state.value = state.value + ("A3122" to old.copy(fresh = false))
        }
    }

    private fun keepCaseHistory(old: FirmwareEndpointRecord?, version: String?): Boolean {
        val lastDirect = caseSource == CaseSource.LAST_DIRECT
        // A bud can relay a cached version after reconnect or process restart.
        if (!lastDirect && old?.confirmed != true) return false
        val previous = old?.active ?: return false
        val comparison = version?.let { FirmwareCatalog.compareBuilds("A3122", it, previous) } ?: return true
        return comparison < 0 || (lastDirect && comparison == 0)
    }

    @Synchronized fun disconnected() {
        caseSource = CaseSource.FORWARDED
        state.value = state.value.mapValues { it.value.disconnected() }
    }

    @Synchronized fun versionSessionEnded() {
        if (caseSource == CaseSource.DIRECT) caseSource = CaseSource.LAST_DIRECT
    }

    @Synchronized fun caseRouteEnded(model: String = "A3122") {
        if (model !in caseModels) return
        if (model == "A3122") caseSource = CaseSource.FORWARDED
        val old = state.value[model] ?: return
        state.value = state.value + (model to old.disconnected())
    }

    private fun load(model: String): FirmwareEndpointRecord? {
        val key = "$addressKey:$model:"
        val name = preferences.getString(key + "phase", null) ?: return null
        val phase = FirmwareUpdatePhase.entries.firstOrNull { it.name == name } ?: return null
        return FirmwareEndpointRecord(
            active = preferences.getString(key + "active", null), staged = preferences.getString(key + "staged", null),
            target = preferences.getString(key + "target", null), phase = phase,
            flags = preferences.getInt(key + "flags", -1).takeIf { it >= 0 },
        ).disconnected()
    }

    private fun save(model: String, next: FirmwareEndpointRecord) {
        if (next == state.value[model]) return
        val key = "$addressKey:$model:"
        preferences.edit {
            putString(key + "active", next.active)
            putString(key + "staged", next.staged)
            putString(key + "target", next.target)
            putString(key + "phase", next.phase.name)
            putInt(key + "flags", next.flags ?: -1)
        }
        state.value = state.value + (model to next)
    }
}
