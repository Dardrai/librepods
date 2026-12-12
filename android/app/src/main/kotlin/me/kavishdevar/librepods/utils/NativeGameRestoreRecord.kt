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

    private fun matchesRequest(value: GameNativeReceipt) = value.server == server && value.operation == 3 &&
        value.serial == serial && value.lease == lease && value.requestPeer == peer &&
        value.requestMedia == media && value.requestEncoder == encoder && value.requestAcl == acl

    fun matches(value: GameNativeReceipt) = matchesRequest(value) &&
        value.routeValid && value.host.peer == peer && value.host.mediaGeneration == media &&
        value.acl == acl && value.mediaCid == cid &&
        ((value.startedNs == startedNs && value.encoderGeneration == encoder) ||
            (value.startedNs > startedNs && value.encoderGeneration >= encoder))

    private fun receiverReady(value: GameNativeReceipt) = value.supported && value.host.streaming &&
        value.host.encoderReady && value.host.reporting && !value.host.scoOrMicrophone

    fun ready(value: GameNativeReceipt) = matches(value) && receiverReady(value) && value.restored &&
        value.clockSettled && value.clockPhase !in 2..3

    // The app may have exited after submitting a successor Prepare but before
    // atomically moving this record. Only a newer, fully idle request for this
    // very channel and newer Start can retire the old serial. It conveys no
    // authority to change the old controller or acknowledge a receiver write.
    private fun settledSuccessor(value: GameNativeReceipt) =
        value.server == server && value.serial > serial && value.startedNs > startedNs &&
            value.host.mediaGeneration == media && value.mediaCid == cid && value.acl == acl &&
            value.encoderGeneration >= encoder && value.host.peer == peer && value.nativeIdle &&
            (value.restored || value.noControllerMutation) && receiverReady(value) && from(value) != null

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
