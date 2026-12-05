package me.kavishdevar.librepods.core.bluetooth.aacp

import com.google.protobuf.ByteString
import me.kavishdevar.librepods.core.bluetooth.aacp.rtbuddy.proto.SensorDataWX
import me.kavishdevar.librepods.core.data.apple.MotionReport

/** Device-supplied service numbers are accepted only with an exact supported HID layout. */
internal class SensorReports {
    data class Motion(val horizontal: Int, val vertical: Int) {
        var report: MotionReport? = null
            internal set
    }
    data class HeartRate(val bpm: Int, val confidence: Int)
    data class Batch(val motionMappingChanged: Boolean, val heartRateMappingChanged: Boolean,
        val motions: List<Motion>, val heartRate: HeartRate?) {
        val mappingChanged get() = motionMappingChanged || heartRateMappingChanged
    }
    var motionService: Int? = null
        private set
    var heartRateService: Int? = null
        private set
    var motionDescriptorSeen = false
        private set
    private var heartDescriptorSeen = false
    private var lastDescriptorSequence: Int? = null
    private var atSequenceWrap = false

    fun receive(data: SensorDataWX, legacyMotionService: Int?): Batch {
        val previousMotion = effectiveMotionService(legacyMotionService)
        val changed = discover(data, atSequenceWrap)
        atSequenceWrap = data.seq == MAX_ENVELOPE_SEQUENCE || (data.seq == 0 && atSequenceWrap)
        // A heart descriptor can also retire a legacy fallback address it now owns.
        val motionChanged = (changed and MOTION_MAPPING_CHANGED) != 0 ||
            previousMotion != effectiveMotionService(legacyMotionService)
        return Batch(motionChanged, (changed and HEART_MAPPING_CHANGED) != 0,
            motions(data, legacyMotionService), heartRate(data))
    }

    private fun discover(data: SensorDataWX, atSequenceWrap: Boolean): Int {
        if (data.logType !in setOf(1, 3) || data.sensorDescriptorCount !in 1..96) return 0
        val announced = data.sensorDescriptorList.mapNotNull { descriptor ->
            val service = descriptor.serviceValue.takeIf { it in 1..127 } ?: return 0
            SensorDescriptorLayout.parse(descriptor.sensorDescriptor.toByteArray())?.let { service to it }
        }
        if (announced.any { item -> announced.any {
                (item.first == it.first) != (item.second == it.second) } }) return 0
        // A descriptor at one can follow normal rollover even when the most recent descriptors are older.
        val continued = atSequenceWrap && announced.isNotEmpty() && announced.all { (service, kind) ->
            service == when (kind) {
                SensorDescriptorLayout.Kind.MOTION -> motionService
                SensorDescriptorLayout.Kind.HEART_RATE -> heartRateService
            }
        }
        val restart = data.seq == 1 && (lastDescriptorSequence ?: 0) > 1 && !continued
        var motion = if (restart) null else motionService
        var heart = if (restart) null else heartRateService
        for ((service, kind) in announced) when (kind) {
            SensorDescriptorLayout.Kind.MOTION -> { if (heart == service) return 0; motion = service }
            SensorDescriptorLayout.Kind.HEART_RATE -> { if (motion == service) return 0; heart = service }
        }
        val changed = (if (restart || motion != motionService) MOTION_MAPPING_CHANGED else 0) or
            (if (restart || heart != heartRateService) HEART_MAPPING_CHANGED else 0)
        motionService = motion
        heartRateService = heart
        motionDescriptorSeen = motionDescriptorSeen || motion != null
        heartDescriptorSeen = heartDescriptorSeen || heart != null
        lastDescriptorSequence = data.seq
        return changed
    }

    private fun effectiveMotionService(fallback: Int?): Int? = motionService ?:
        fallback?.takeUnless { motionDescriptorSeen || it == heartRateService }

    private fun motions(data: SensorDataWX, fallback: Int?): List<Motion> {
        if (data.logType !in setOf(1, 3, 5, 7)) return emptyList()
        val service = effectiveMotionService(fallback) ?: return emptyList()
        val shortEnvelope = data.logType == 5 || data.logType == 7
        if (data.logType == 7 && data.anotherSensorStreamCount != 1) return emptyList()
        if (data.anotherSensorStreamCount == 0) {
            if (!data.hasCommand() || shortEnvelope || data.command.serviceValue != service) return emptyList()
            return listOfNotNull(readMotion(data.command.payload.toByteArray()))
        }
        if (data.hasCommand() || motionService == null) return emptyList()
        return data.anotherSensorStreamList.mapNotNull { packedMotion(it, service, shortEnvelope) }
    }

    private fun packedMotion(packed: ByteString, service: Int, shortEnvelope: Boolean): Motion? {
        val validSize = if (shortEnvelope) packed.size() == 58 else packed.size() in setOf(58, 60)
        if (!validSize || packed.byteAt(0).toInt() and 255 != service || packed.byteAt(1) != 0.toByte()) return null
        return readMotion(packed.substring(2).toByteArray())
    }

    private fun readMotion(bytes: ByteArray): Motion? {
        if (bytes.size !in setOf(56, 58) || (bytes.size == 56 && (motionService == null || bytes[0] != 1.toByte()))) return null
        fun signed(offset: Int) = ((bytes[offset].toInt() and 255) or
            ((bytes[offset + 1].toInt() and 255) shl 8)).toShort().toInt()
        return Motion(signed(28), signed(30)).also { it.report = MotionReport.parse(bytes) }
    }

    private fun heartRate(data: SensorDataWX): HeartRate? {
        if (data.logType !in setOf(1, 3) || !data.hasCommand()) return null
        val service = data.command.serviceValue
        if (heartRateService != null) {
            if (service != heartRateService) return null
        } else if (heartDescriptorSeen || service !in setOf(19, 20, 84) || service == motionService) return null
        val bytes = data.command.payload.toByteArray()
        if (bytes.size != 18 || bytes[1].toInt() and 255 !in 30..220 || bytes[2].toInt() and 255 < 0x80 ||
            HEART_TAILS.none { it.indices.all { index -> it[index] == bytes[15 + index] } }) return null
        return HeartRate(bytes[1].toInt() and 255, bytes[2].toInt() and 255)
    }

    companion object {
        private const val MAX_ENVELOPE_SEQUENCE = 0x3fff
        private const val MOTION_MAPPING_CHANGED = 1
        private const val HEART_MAPPING_CHANGED = 2
        private val HEART_TAILS = listOf("100000", "100080", "200000", "208000", "200280", "208280")
            .map { tail -> tail.chunked(2).map { it.toInt(16).toByte() }.toByteArray() }
    }
}
