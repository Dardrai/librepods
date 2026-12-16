/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.utils

/** Version 2 added packet readback. Version 3 reports the active flush policy and short-motion advertisement. */
internal class NativeGameSnapshot private constructor(private val values: LongArray) {
    val supported get() = values[1] == 1L
    val busy get() = values[2] == 1L
    val phase get() = values[3].toInt()
    val operation get() = values[4].toInt()
    val serial get() = values[5]
    val leaseOwner get() = values[6]
    val error get() = values[7].toInt()
    val baselineKnown get() = values[9] == 1L
    val baselineSlots get() = values[10].toInt()
    val currentKnown get() = values[11] == 1L
    val currentSlots get() = values[12].toInt()
    val restorePending get() = values[13] == 1L || packetPending || packetRestorePending ||
        (packetBaselineKnown && packetBaseline != packetCurrent && !packetOwnerRetired)
    val cancelled get() = values[14] == 1L
    val requestMediaGeneration get() = values[15]
    val requestEncoderGeneration get() = values[16]
    val requestAclHandle get() = values[17].toInt()
    val requestPeer get() = ByteArray(6) { values[18 + it].toByte() }
    val submittedSerial get() = values[42]
    val mediaGeneration get() = values[24]
    val encoderGeneration get() = values[25]
    val startedNs get() = values[26]
    val startedMs get() = startedNs / 1_000_000
    val delayReceivedMs get() = values[28] / 1_000_000
    val observedNs get() = values[29]
    val observedMs get() = observedNs / 1_000_000
    val mediaCid get() = values[30].toInt()
    val aclHandle get() = values[31].toInt()
    val peer get() = ByteArray(6) { values[36 + it].toByte() }
    val hostFlags get() = values[35].toInt()
    val routeValid get() = hostFlags and 1 != 0
    val streaming get() = hostFlags and 2 != 0
    val encoderReady get() = hostFlags and 4 != 0
    val reporting get() = hostFlags and 8 != 0
    val delayValid get() = hostFlags and 16 != 0
    val nativeSco get() = hostFlags and 32 != 0
    val delayTenths get() = values[32].toInt()
    val delaySerial get() = values[27]
    val delayReceivedNs get() = values[28]
    val lastOpcode get() = values[53].toInt()
    val controllerStatus get() = values[54].toInt()
    val completedHandle get() = values[55].toInt()
    // Capability comes from the trusted encoder interface; owned completion below
    // remains unavailable until an exact Begin request receives its own serial.
    val clockAvailable get() = values[43] != 0L
    val clockSettled get() = values[43] !in 2L..3L && values[45] == 10L
    val holding get() = values[56] == 1L
    val clockPending get() = values[57] == 1L
    val leaseDeadlineNs get() = values[58]
    val leaseDeadlineMs get() = values[58] / 1_000_000
    val clockRequestSerial get() = values[59]
    val clockObservedNs get() = values[60]
    val clockPhase get() = values[62].toInt()
    val clockSerial get() = values[63]
    val clockEncoderGeneration get() = values[64]
    val clockPeer get() = ByteArray(6) { values[65 + it].toByte() }
    val clockRequestedInterval get() = values[71].toInt()
    val clockInterval get() = values[72].toInt()
    val clockDriftMs get() = values[73].toInt()
    val keepFlushBaseline get() = values.getOrNull(86)?.let { it == 1L }
    val shortMotionPublished get() = values.getOrNull(87) == 1L
    val senderGapEndUs get() = if (values.getOrNull(90) == 1L) values[88] else null
    val senderGapUs get() = values.getOrElse(89) { 0L }
    val expiredSourceUnits get() = values.getOrNull(91)?.takeIf { it >= 0 }
    val scoResumes get() = values.getOrElse(92) { 0L }
    val packetBaselineKnown get() = values.size >= 86 && values[79] == 1L
    val packetBaseline get() = if (values.size >= 86) values[80].toInt() else 0
    val packetCurrent get() = if (values.size >= 86) values[81].toInt() else 0
    val packetPending get() = values.size >= 86 && values[82] == 1L
    val packetRestorePending get() = values.size >= 86 && values[83] == 1L
    // Native ACL retirement clears debt but retains mask history; it does not verify a baseline write.
    private val packetOwnerRetired get() = values.size >= 86 && values[85] == 3L && values[84] == 0L &&
        !packetPending && !packetRestorePending
    /** Flush readback is confirmed and packet cleanup is resolved, including a retired packet ACL. */
    val restored get() = !holding && !busy && !restorePending && !clockPending && clockInterval == 10 && baselineKnown && currentKnown &&
        baselineSlots == currentSlots && !packetPending && !packetRestorePending &&
        (!packetBaselineKnown || packetBaseline == packetCurrent || packetOwnerRetired)
    // Runtime resets each accepted Prepare, checks its owner before the first HCI read,
    // and records a captured baseline plus restore debt before any controller write.
    val noControllerMutation get() = supported && operation == 3 && phase == 9 && error == 3 &&
        serial > 0 && leaseOwner > 0 && !busy && !holding && !baselineKnown && !currentKnown &&
        !restorePending && lastOpcode == 0 && controllerStatus == 255 && completedHandle == 65535 &&
        clockRequestSerial == 0L && !clockPending && clockPhase == 0 && clockSerial == 0L && clockInterval == 10

    fun sameHost(peer: ByteArray) = this.peer.contentEquals(peer) && routeValid &&
        mediaGeneration > 0 && encoderGeneration > 0 && aclHandle in 0..0xeff

    fun sameMediaChannel(before: NativeGameSnapshot) = before.mediaGeneration > 0 &&
        before.aclHandle in 0..0xeff && mediaGeneration == before.mediaGeneration &&
        aclHandle == before.aclHandle && mediaCid == before.mediaCid && peer.contentEquals(before.peer)

    fun isFreshStartAfter(before: NativeGameSnapshot) = sameMediaChannel(before) &&
        supported && streaming && encoderReady && !nativeSco && sameHost(before.peer) &&
        startedNs > before.startedNs

    // Deliberately excludes peer identifiers and raw payloads from diagnostic logs.
    fun summary() = "supported=$supported busy=$busy phase=$phase serial=$serial error=$error " +
        "route=$routeValid streaming=$streaming delay=$delayTenths delaySerial=$delaySerial " +
        "hostFlags=$hostFlags reporting=$reporting delayValid=$delayValid encoderReady=$encoderReady " +
        "clockAvailable=$clockAvailable mediaGeneration=$mediaGeneration encoderGeneration=$encoderGeneration " +
        "baselineKnown=$baselineKnown baseline=$baselineSlots currentKnown=$currentKnown " +
        "current=$currentSlots restorePending=$restorePending restored=$restored noControllerMutation=$noControllerMutation " +
        "opcode=$lastOpcode controllerStatus=$controllerStatus holding=$holding " +
        "packetBaseline=$packetBaseline packetCurrent=$packetCurrent packetPending=$packetPending packetRestorePending=$packetRestorePending " +
        "clockRequest=$clockRequestSerial clockPending=$clockPending clockPhase=$clockPhase " +
        "clockSerial=$clockSerial clockInterval=$clockInterval clockDrift=$clockDriftMs " +
        "clockActualFrames=${values[74]} clockNominalFrames=${values[75]} clockProgressFrames=${values[76]} " +
        "snapshotVersion=${values[0]} operation=$operation nativeRestorePending=${values[13]} cancelled=$cancelled " +
        "requestMediaGeneration=$requestMediaGeneration requestEncoderGeneration=$requestEncoderGeneration " +
        "requestAclHandle=$requestAclHandle aclHandle=$aclHandle " +
        "packetBaselineKnown=$packetBaselineKnown packetReady=${values.getOrNull(84)} packetError=${values.getOrNull(85)} " +
        "packetOwnerRetired=$packetOwnerRetired " +
        "globalClockPhase=${values[43]} globalClockSerial=${values[44]} globalClockInterval=${values[45]} " +
        "expiredSourceUnits=$expiredSourceUnits"

    companion object {
        private fun validPacketPolicy(input: LongArray) =
            listOf(79, 82, 83, 84).all { input[it] in 0L..1L } &&
                (80..81).all { input[it] in 0L..65535L } && input[85] in 0L..7L

        fun parse(input: LongArray): NativeGameSnapshot? {
            val size = when (input.firstOrNull()) {
                1L -> 79
                2L -> 86
                3L -> 88
                4L -> 90
                5L -> 91
                6L -> 92
                7L -> 93
                else -> return null
            }
            if (input.size != size || input[61] != 1L) return null
            if (size >= 86 && !validPacketPolicy(input)) return null
            if (size >= 88 && (input[86] !in 0L..1L || input[87] !in 0L..1L)) return null
            if (size >= 90 && ((input[88] == 0L) != (input[89] == 0L) || input[89] in 1L..14_999L)) return null
            if (size >= 91) {
                if (input[90] !in 0L..1L || (input[90] == 0L && input[88] != 0L)) return null
            }
            if (input.indices.any { index ->
                when (index) {
                    47, 76 -> false // Signed clock offsets.
                    91 -> input[index] < -1 // A missing source counter is -1.
                    else -> input[index] < 0
                }
            }) return null
            if (listOf(1, 2, 9, 11, 13, 14, 56, 57).any { input[it] !in 0L..1L } ||
                input[3] !in 0L..11L || input[4] !in 1L..3L || input[7] !in 0L..7L ||
                input[10] !in 0L..2047L || input[12] !in 0L..2047L ||
                input[17] !in 0L..65535L || input[31] !in 0L..65535L ||
                input[30] !in 0L..65535L || input[32] !in 0L..65535L ||
                input[33] !in 0L..255L || input[34] !in 0L..255L || input[35] !in 0L..63L ||
                input[43] !in 0L..6L || input[45] !in 9L..11L || input[46] !in 0L..500L ||
                input[53] !in 0L..65535L || input[54] !in 0L..255L || input[55] !in 0L..65535L ||
                input[62] !in 0L..6L || input[71] !in 9L..11L || input[72] !in 9L..11L ||
                input[73] !in 0L..500L ||
                ((18..23) + (36..41) + (65..70)).any { input[it] !in 0L..255L }) return null
            return NativeGameSnapshot(input.copyOf())
        }
    }
}
