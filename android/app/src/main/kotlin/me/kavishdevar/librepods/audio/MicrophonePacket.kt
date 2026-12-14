/* Copyright (C) 2026 LibrePods contributors; GPL-3.0-or-later. */
package me.kavishdevar.librepods.audio

import me.kavishdevar.librepods.core.data.audio.MicrophoneFrame

/** AACP 0x58 uplink. The packet clock and each unit's position are independent. */
object MicrophonePacket {
    data class AccessUnit(val timestamp: Long, val bytes: ByteArray)

    fun isMicrophoneMessage(packet: ByteArray): Boolean = packet.size >= 6 &&
        packet[0] == 4.toByte() && packet[1] == 0.toByte() &&
        packet[2] == 4.toByte() && packet[3] == 0.toByte() &&
        packet[4] == 0x58.toByte() && packet[5] == 0.toByte()

    fun isAudio(packet: ByteArray): Boolean = isMicrophoneMessage(packet) &&
        packet.size >= 8 && packet[6] == 1.toByte() && packet[7] == 0.toByte()

    /** Read this only after parse() validated the entire SDU. Pro 3 9B47 writes milliseconds here. */
    internal fun packetClock(packet: ByteArray): Long {
        require(packet.size > 22 && isAudio(packet))
        var clock = 0L
        for (index in 21 downTo 18) clock = (clock shl 8) or (packet[index].toLong() and 0xffL)
        return clock
    }

    /** No AU escapes validation when a later record in the SDU is truncated. */
    fun parse(packet: ByteArray): List<AccessUnit> {
        require(isAudio(packet) && packet.size > 22) { "Invalid microphone SDU header" }
        return MicrophoneFrame.parsePacket(packet).map { AccessUnit(it.timestamp.toLong(), it.accessUnit) }
    }
}
