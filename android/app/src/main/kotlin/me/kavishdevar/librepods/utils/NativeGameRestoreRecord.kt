/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.utils

internal data class NativeGameRestoreRecord(val server: String, val serial: Long, val lease: Long,
    val peer: List<Int>, val media: Long, val encoder: Long, val acl: Int, val cid: Int, val startedNs: Long) {
    val valid get() = NativeGameTransportRules.validNonce(server) && serial > 0 && lease > 0 &&
        peer.size == 6 && peer.all { it in 0..255 } && peer.any { it != 0 } && peer.any { it != 255 } &&
        media > 0 && encoder > 0 && acl in 0..0xeff && cid in 0x40..0xfffe && startedNs > 0

    // A new media epoch drops authority over the old Prepare even on the same physical link.
    // The next activation still needs the ordinary baseline timing gate.
    fun retiredBy(value: GameNativeReceipt) =
        (value.server != null && value.server != server) ||
            (value.server == server && value.routeValid && value.host.mediaGeneration > media)

    private fun sameChannel(value: GameNativeReceipt) = value.server == server && value.operation == 3 &&
        value.requestPeer == peer && value.requestMedia == media && value.requestAcl == acl &&
        value.routeValid && value.host.peer == peer && value.host.mediaGeneration == media &&
        value.acl == acl && value.mediaCid == cid

    private fun sameRequest(value: GameNativeReceipt) = sameChannel(value) &&
        value.serial == serial && value.lease == lease && value.requestEncoder == encoder

    fun matches(value: GameNativeReceipt) = sameRequest(value) &&
        ((value.startedNs == startedNs && value.encoderGeneration == encoder) ||
            (value.startedNs > startedNs && value.encoderGeneration >= encoder))

    private fun receiverReady(value: GameNativeReceipt) = value.supported && value.host.streaming &&
        value.host.encoderReady && value.host.reporting && !value.host.scoOrMicrophone

    fun ready(value: GameNativeReceipt) = matches(value) && receiverReady(value) && value.restored &&
        value.clockSettled && value.clockPhase !in 2..3

    // A feeding reset retires the encoder without producing a new Bluetooth Start.
    // Permit a manual Stop/Start only. The new encoder cannot authorize a restore
    // write or acknowledge the saved write on this Start.
    fun canRestartAfterFeedingReset(value: GameNativeReceipt) =
        sameRequest(value) && value.startedNs == startedNs && value.encoderGeneration > encoder &&
            receiverReady(value) && value.restored && value.nativeIdle

    private fun idleSuccessor(value: GameNativeReceipt) = sameChannel(value) &&
        value.serial > serial && value.lease > 0 && value.nativeIdle && receiverReady(value)

    // Returning ownership can issue a new Prepare on the old Start. If it failed
    // before controller I/O, only the manual Stop/Start is safe on this stream.
    fun canRestartAfterFailedPrepare(value: GameNativeReceipt) =
        idleSuccessor(value) && value.noControllerMutation && value.startedNs == startedNs &&
            value.requestEncoder == encoder && value.encoderGeneration == encoder

    // The app may have exited after submitting a successor Prepare but before
    // atomically moving this record. Only a newer, fully idle request for this
    // very channel and newer Start can retire the old serial. It conveys no
    // authority to change the old controller or acknowledge a receiver write.
    private fun settledSuccessor(value: GameNativeReceipt) =
        idleSuccessor(value) && value.startedNs > startedNs && value.encoderGeneration >= encoder &&
            (value.restored || value.noControllerMutation) &&
            // After a real Start the failed request may still name the original encoder.
            (value.requestEncoder == value.encoderGeneration ||
                (value.noControllerMutation && value.requestEncoder == encoder))

    fun canRestoreReceiver(value: GameNativeReceipt) = ready(value) || settledSuccessor(value) ||
        (NativeGameTransportRules.validNonce(value.server) && retiredBy(value) && value.routeValid &&
            value.host.peer == peer && value.host.mediaGeneration > 0 && value.encoderGeneration > 0 &&
            value.acl in 0..0xeff && value.mediaCid in 0x40..0xfffe && value.startedNs > 0 &&
            receiverReady(value) && value.nativeIdle)

    companion object {
        fun from(value: GameNativeReceipt): NativeGameRestoreRecord? {
            val server = value.server ?: return null
            return NativeGameRestoreRecord(server, value.serial, value.lease, value.host.peer,
                value.host.mediaGeneration, value.encoderGeneration, value.acl, value.mediaCid,
                value.startedNs).takeIf { it.valid && it.matches(value) }
        }
    }
}
