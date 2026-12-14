/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.utils

internal fun sameGameControl(a: GameControlOwner?, b: GameControlOwner?): Boolean {
    if (a == null || b == null) return a == null && b == null
    return a.socket === b.socket && a.session == b.session && a.peer == b.peer &&
        a.remoteMediaGeneration == b.remoteMediaGeneration
}

/** Only an outstanding restore for the exact pair can outlive a controller hold. */
internal class GameReceiverRecovery(private val ports: NativeGameModePorts) {
    var replacement: NativeGameRestoreRecord? = null; private set
    private var replacementOwner: GameControlOwner? = null
    private var replacementWrite: GameTargetWrite? = null
    private var replacementRoute: GameNativeReceipt? = null
    private var replacementRetried = false

    val waitingForReport get() = replacementWrite?.let { it.mayHaveReachedRemote &&
        ports.nowMs() - it.observedAfterMs in 0..NativeGameModePolicy.REPORT_WINDOW_MS } == true

    fun canRestart(control: GameControlOwner?, value: GameNativeReceipt?): Boolean {
        val write = replacementWrite ?: return false
        val record = replacement ?: return false
        return replacementRetried && write.mayHaveReachedRemote &&
            ports.nowMs() - write.observedAfterMs > NativeGameModePolicy.REPORT_WINDOW_MS &&
            control != null && sameGameControl(control, replacementOwner) && ports.owns(control) &&
            value != null && value.nativeIdle && record.canRestoreReceiver(value) &&
            write.preflight?.sameReceiverRoute(value) == true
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
        replacementRetried = false
    }

    suspend fun reconcile(control: GameControlOwner?, value: GameNativeReceipt?,
        allowed: Boolean, retryWithoutWire: Boolean): Boolean {
        val record = replacement ?: return false
        val ownerChanged = control != null && !sameGameControl(control, replacementOwner)
        val retryRefusedWrite = replacementWrite?.mayHaveReachedRemote == false && (retryWithoutWire || ownerChanged)
        if (retryRefusedWrite) track(record)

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
        return value.host.mediaGeneration > attempted.host.mediaGeneration ||
            (value.host.mediaGeneration == attempted.host.mediaGeneration && value.startedNs > attempted.startedNs)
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
        val retry = write?.mayHaveReachedRemote == true && !replacementRetried &&
            sameGameControl(control, replacementOwner) && replacementRoute?.sameReceiverRoute(value) == true &&
            ports.nowMs() - write.observedAfterMs > NativeGameModePolicy.REPORT_WINDOW_MS
        if (write != null && !retry) return
        if (retry) replacementRetried = true
        val result = ports.restoreReplacedReceiver(control, record, value)
        if (retry && !result.mayHaveReachedRemote) return
        replacementOwner = control
        replacementRoute = value
        replacementWrite = result
    }
}
