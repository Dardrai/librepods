package me.kavishdevar.librepods.core.bluetooth.aacp.packet

import com.google.protobuf.CodedInputStream
import me.kavishdevar.librepods.core.bluetooth.aacp.rtbuddy.proto.SensorDataWX
import me.kavishdevar.librepods.core.bluetooth.aacp.RemoteHid
import me.kavishdevar.librepods.core.bluetooth.aacp.types.RemoteHidBuddyPayload
import me.kavishdevar.librepods.core.bluetooth.aacp.types.MessageOpcode
import me.kavishdevar.librepods.core.bluetooth.aacp.types.Opcode
import me.kavishdevar.librepods.core.bluetooth.aacp.types.RTBuddyDescriptor
import me.kavishdevar.librepods.core.bluetooth.aacp.types.RTBuddyPayload
import me.kavishdevar.librepods.core.bluetooth.aacp.types.SensorDataWxBuddyPayload
import me.kavishdevar.librepods.core.bluetooth.aacp.types.UnknownBuddyPayload
import me.kavishdevar.librepods.core.devices.PacketDestination

data class RTBuddyPacket(
    val rtBuddyPayload: RTBuddyPayload,

    override val payload: ByteArray,
    override val destination: PacketDestination,
) : AACPPacket {

    override val type: AACPPacketType = AACPPacketType.MESSAGE
    override val service: Byte = 0x04
    override val opcode: Opcode = MessageOpcode.BUDDY_COMMAND

    companion object {
        fun parse(
            data: ByteArray,
            destination: PacketDestination = PacketDestination.HOST,
        ): RTBuddyPacket {
            val payload = if (
                data.size >= 6 &&
                data[0] == AACPPacketType.MESSAGE.value &&
                data[4] == MessageOpcode.BUDDY_COMMAND.value
            ) {
                data.copyOfRange(6, data.size)
            } else {
                data
            }

            require(payload.size >= 6) {
                "RTBuddy packet is too short: ${payload.size}"
            }

            val descriptorValue =
                (payload[0].toUInt() and 0xFFu) or
                    ((payload[1].toUInt() and 0xFFu) shl 8) or
                    ((payload[2].toUInt() and 0xFFu) shl 16) or
                    ((payload[3].toUInt() and 0xFFu) shl 24)

            val length =
                (payload[4].toInt() and 0xFF) or
                    ((payload[5].toInt() and 0xFF) shl 8)

            require(length <= 16_384 && payload.size == 6 + length) {
                "RTBuddy payload truncated: expected $length bytes, got ${payload.size - 6}"
            }

            val descriptor = RTBuddyDescriptor.fromValue(descriptorValue)
            val data = payload.copyOfRange(6, 6 + length)

            val rtBuddyPayload: RTBuddyPayload = when (descriptor) {
                RTBuddyDescriptor.SENSOR -> {
                    require(RemoteHid.packets(data) != null) { "Malformed RemoteHID batch" }
                    RemoteHidBuddyPayload(data)
                }
                RTBuddyDescriptor.SENSOR_DATA_WX -> SensorDataWxBuddyPayload(decodeSensorData(data))

                else -> {
                    UnknownBuddyPayload(
                        descriptor = descriptor,
                        descriptorValue = descriptorValue,
                        data = data,
                    )
                }
            }

            return RTBuddyPacket(
                rtBuddyPayload = rtBuddyPayload,
                payload = payload,
                destination = destination,
            )
        }

        private fun decodeSensorData(data: ByteArray): SensorDataWX {
            val knownTrailer = data.size >= 2 && data[data.size - 1] == 0xff.toByte() &&
                data[data.size - 2] == 0xff.toByte()
            val motionTrailer = hasMotionTrailer(data)
            val hasTrailer = knownTrailer || motionTrailer
            val size = if (hasTrailer) data.size - 2 else data.size
            val decoded = SensorDataWX.parser().parseFrom(data, 0, size)
            require((decoded.logType == 5) == hasTrailer || motionTrailer) { "Unexpected SensorDataWX trailer" }
            return decoded
        }

        private fun hasMotionTrailer(data: ByteArray): Boolean {
            // 9B47 short motion carries this footer in type 5 on Tahoe and type 7 on the Pixel.
            if (data.size !in 64..67) return false
            val input = CodedInputStream.newInstance(data)
            var tag = input.readTag()
            if (tag == 0x08) {
                input.readInt32() // Field 1, envelope sequence.
                tag = input.readTag()
            }
            if (tag != 0x10 || input.readInt32() !in setOf(5, 7) || input.readTag() != 0x1a) return false
            val recordSize = input.readRawVarint32()
            val start = input.totalBytesRead
            return recordSize == 58 && start + recordSize + 2 == data.size &&
                data[start].toInt() in 1..127 && data[start + 1] == 0.toByte() && data[start + 2] == 1.toByte()
        }

        fun create(
            rtBuddyPayload: RTBuddyPayload,
            destination: PacketDestination = PacketDestination.DEVICE,
        ): RTBuddyPacket {
            val data = when (rtBuddyPayload) {
                is RemoteHidBuddyPayload -> rtBuddyPayload.data.also {
                    require(RemoteHid.packets(it) != null) { "Malformed RemoteHID batch" }
                }
                is SensorDataWxBuddyPayload ->
                    rtBuddyPayload.data.toByteArray() +
                        if (rtBuddyPayload.data.logType == 5) byteArrayOf(0xff.toByte(), 0xff.toByte()) else byteArrayOf()

                is UnknownBuddyPayload ->
                    rtBuddyPayload.data
            }

            val descriptorValue = when (rtBuddyPayload) {
                is RemoteHidBuddyPayload -> rtBuddyPayload.descriptor.value
                is SensorDataWxBuddyPayload ->
                    rtBuddyPayload.descriptor.value

                is UnknownBuddyPayload ->
                    rtBuddyPayload.descriptorValue
            }

            require(data.size <= 16_384) {
                "RTBuddy payload too large: ${data.size}"
            }

            val payload = byteArrayOf(
                (descriptorValue and 0xFFu).toByte(),
                ((descriptorValue shr 8) and 0xFFu).toByte(),
                ((descriptorValue shr 16) and 0xFFu).toByte(),
                ((descriptorValue shr 24) and 0xFFu).toByte(),
                (data.size and 0xFF).toByte(),
                ((data.size shr 8) and 0xFF).toByte(),
            ) + data

            return RTBuddyPacket(
                rtBuddyPayload = rtBuddyPayload,
                payload = payload,
                destination = destination,
            )
        }
    }
}
