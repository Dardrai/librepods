/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.utils

internal fun sameGameControl(a: GameControlOwner?, b: GameControlOwner?): Boolean {
    if (a == null || b == null) return a == null && b == null
    return a.socket === b.socket && a.session == b.session && a.peer == b.peer &&
        a.remoteMediaGeneration == b.remoteMediaGeneration && a.ownerGeneration == b.ownerGeneration
}

/** Only an outstanding restore for the exact pair can outlive a controller hold. */
internal class GameReceiverRecovery(private val ports: NativeGameModePorts) {
    var replacement: NativeGameRestoreRecord? = null; private set
    private var replacementOwner: GameControlOwner? = null
    private var replacementWrite: GameTargetWrite? = null
    private var replacementRoute: GameNativeReceipt? = null
    private enum class Retry { AVAILABLE, WAITING_FOR_ADMISSION, SUBMITTED }
    private var retry = Retry.AVAILABLE

    val waitingForReport get() = replacementWrite?.let { it.mayHaveReachedRemote &&
        ports.nowMs() - it.observedAfterMs in 0..NativeGameModePolicy.REPORT_WINDOW_MS } == true

    fun canRestart(control: GameControlOwner?, value: GameNativeReceipt): Boolean {
        val record = replacement ?: return false
        if (control?.peer != record.peer || !ports.owns(control) || !value.nativeIdle) return false
        if (record.canRestartAfterFeedingReset(value)) return true
        val write = replacementWrite ?: return record.canRestartAfterFailedPrepare(value)
        if (!sameGameControl(control, replacementOwner) || !record.canRestoreReceiver(value)) return false
        return canRestartAfterWrite(value, write)
    }

    private fun canRestartAfterWrite(value: GameNativeReceipt, write: GameTargetWrite): Boolean {
        if (write.mayHaveReachedRemote && ports.nowMs() - write.observedAfterMs <= NativeGameModePolicy.REPORT_WINDOW_MS)
            return false
        val attempted = replacementRoute ?: return false
        // A feeding reset can also interrupt a restore on a later Start than the journal's.
        // Only a manual restart is allowed. The old reply cannot clear the pending write.
        if (value.encoderGeneration > attempted.encoderGeneration)
            return attempted.sameStream(value) && attempted.serial == value.serial && attempted.lease == value.lease
        // An interrupted write has no proof for accepting a reply. After its own
        // deadline, a manual restart still requires the exact attempted stream.
        return retry == Retry.SUBMITTED && write.mayHaveReachedRemote &&
            (write.preflight ?: attempted).sameReceiverRoute(value)
    }

    fun inheritance(control: GameControlOwner, value: GameNativeReceipt, previous: NativeGameRestoreRecord?,
        normalFirst: Boolean): NativeGameRestoreRecord? {
        val saved = replacement ?: previous ?: return null
        if (replacementWrite != null || control.peer != saved.peer || !ports.owns(control)) return null
        val needsRefill = normalFirst || saved.retiredBy(value) || value.startedNs > saved.startedNs
        return saved.takeIf { needsRefill && it.canRestoreReceiver(value) }
    }

    fun track(record: NativeGameRestoreRecord?) {
        replacement = record
        replacementOwner = null
        replacementWrite = null
        replacementRoute = null
        retry = Retry.AVAILABLE
    }

    suspend fun reconcile(control: GameControlOwner?, value: GameNativeReceipt?,
        allowed: Boolean, retryWithoutWire: Boolean): Boolean {
        val record = replacement ?: return false
        val ownerChanged = control != null && !sameGameControl(control, replacementOwner)
        val retryRefusedWrite = replacementWrite?.mayHaveReachedRemote == false && (retryWithoutWire || ownerChanged)
        if (retryRefusedWrite) track(record)
        // A refused second attempt leaves the first wire receipt in force.
        // Polls alone cannot re-arm it or transfer it to a new control owner.
        if (retryWithoutWire && retry == Retry.WAITING_FOR_ADMISSION) retry = Retry.AVAILABLE

        if (value == null || control?.peer != record.peer || !ports.owns(control)) return true
        if (!record.canRestoreReceiver(value)) return true
        if (replacementConfirmed(control, value)) {
            ports.forgetReceiverWrite(record)
            track(null)
            return false
        }
        if (allowed) sendReplacementRestore(control, record, value)
        return true
    }

    fun routeRetired(value: GameNativeReceipt?): Boolean {
        val attempted = replacementRoute ?: return false
        if (attempted.server == null || value?.server == null) return false
        if (value.server != attempted.server) return true
        if (!value.routeValid) return false
        if (value.host.mediaGeneration != attempted.host.mediaGeneration)
            return value.host.mediaGeneration > attempted.host.mediaGeneration
        return value.startedNs > attempted.startedNs || value.scoResumes > attempted.scoResumes
    }

    private fun replacementConfirmed(control: GameControlOwner, value: GameNativeReceipt): Boolean {
        val write = replacementWrite ?: return false
        if (!sameGameControl(control, replacementOwner)) return false
        val expected = NativeGameModePolicy.Owner(control.peer, value.host.mediaGeneration, control.session)
        return write.confirmed(expected, value, ports.nowMs(), restoring = true)
    }

    private suspend fun sendReplacementRestore(control: GameControlOwner, record: NativeGameRestoreRecord,
        value: GameNativeReceipt) {
        val write = replacementWrite
        if (write != null && !canRetry(write, control, value)) return
        // Cancellation after a socket write is ambiguous. Only an explicit
        // preflight refusal can give this attempt back.
        if (write != null) retry = Retry.SUBMITTED
        var result: GameTargetWrite? = null
        try {
            result = ports.restoreReplacedReceiver(control, record, value)
        } finally {
            if (write != null && result?.mayHaveReachedRemote == false) {
                retry = Retry.WAITING_FOR_ADMISSION
            } else {
                replacementOwner = control
                replacementRoute = value
                // If interrupted, wait a full reply window without inventing a preflight.
                replacementWrite = result ?: GameTargetWrite(sent = false, observedAfterMs = ports.nowMs())
            }
        }
    }

    private fun canRetry(write: GameTargetWrite, control: GameControlOwner, value: GameNativeReceipt) =
        retry == Retry.AVAILABLE && write.mayHaveReachedRemote &&
            sameGameControl(control, replacementOwner) && replacementRoute?.sameReceiverRoute(value) == true &&
            ports.nowMs() - write.observedAfterMs > NativeGameModePolicy.REPORT_WINDOW_MS
}
