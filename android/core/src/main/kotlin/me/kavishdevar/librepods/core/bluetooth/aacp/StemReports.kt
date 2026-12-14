/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import com.google.protobuf.CodedInputStream
import me.kavishdevar.librepods.core.bluetooth.aacp.rtbuddy.proto.SensorDataWX
import java.io.IOException
import java.security.MessageDigest
import java.util.Collections

enum class StemDiscovery {
    WAITING, UNAVAILABLE, PARTIAL, MISMATCH, READY, RETIRED, SUSPENDED, INVALID, REMOVED, UNSUPPORTED
}

/** A socket-local WX service. Only the current verified stem pair is marked bound. */
data class StemService(val id: Int, val name: String?, val location: Int? = null, val bound: Boolean = false)

/** Signed sensor units. A missing touch channel is a plot break, never an inferred zero.
 * Location is the advertised sensor location and cannot identify the physical ear. */
data class StemTelemetry(
    val location: Int? = null,
    val force: List<Int> = emptyList(),
    val touch: List<Int> = emptyList(),
    val trajectory: List<Int> = emptyList(),
    val count: Long = 0,
    val live: Boolean = false,
    val serviceCount: Int = 0,
    val discovery: StemDiscovery = if (location == null) StemDiscovery.WAITING else StemDiscovery.READY,
    val catalogType: Int? = null,
    val primaryGeneration: Long = 0L,
    val services: List<StemService> = emptyList(),
    val wear: WearTelemetry? = null,
    val primaryRole: Int? = null,
    val gestures: StemGestureHistory = StemGestureHistory(),
    val providerGeneration: Long? = null,
)

internal data class StemBinding(val driver: Int, val relay: Int, val location: Int, val generation: Long)

/** One WX catalog per socket. Announcements can span several envelopes. */
private class StemCatalog {
    private data class Provider(val driver: Boolean, val location: Int)
    val spl = SplReports()
    val host = HostLibMeter()
    private val peers = mutableMapOf<Int, Provider>()
    private val wearLocations = mutableMapOf<Int, Int>()
    var wear: WearReader? = null
        private set
    private val advertised = sortedMapOf<Int, StemService>()
    var services: List<StemService> = emptyList()
        private set
    var catalogType: Int? = null
        private set
    var discovery = StemDiscovery.WAITING
        private set
    private var generation = 0L
    var binding: StemBinding? = null
        private set

    fun receive(data: SensorDataWX) {
        val removal = data.unknownFields.hasField(6)
        if (!removal && data.sensorDescriptorCount == 0) return
        catalogType = data.logType
        // Field 6 has no reviewed removal grammar. Retire the entire pair on such a change.
        if (removal) return retire(StemDiscovery.REMOVED)
        // The normal sensor stack accepts both catalog formats. Neither changes provider identity.
        if (data.logType != 1 && data.logType != 3) return retire(StemDiscovery.UNSUPPORTED)
        if (data.sensorDescriptorCount > 96) return retire()
        if (data.seq == 1) retire()
        announce(data)
    }

    private fun announce(data: SensorDataWX) {
        val seen = mutableSetOf<Int>()
        var changed = false
        var wearChanged = false
        for (entry in data.sensorDescriptorList) {
            val service = entry.serviceValue
            if (service !in 1..127 || !seen.add(service)) return retire()
            if (peers.remove(service) != null) changed = true
            val descriptor = entry.sensorDescriptor.takeIf { it.size() <= 16_384 }
                ?.let { SensorDescriptorLayout.service(it.toByteArray()) }
            advertised[service] = serviceInfo(service, descriptor)
            spl.announce(service, descriptor)
            host.announce(service, descriptor)
            if (updateWearProvider(service, descriptor)) wearChanged = true
            val provider = descriptor?.let(::identify) ?: continue
            peers[service] = provider
            changed = true
        }
        // Even a byte-identical reannouncement of either provider retires an active attempt.
        if (changed) binding = select()
        if (changed || wearChanged) wear = selectWear()
        publishCatalog()
    }

    // Freeze once per announcement. Samples and viewer polls reuse this sorted snapshot.
    private fun publishCatalog() {
        val pair = binding
        services = Collections.unmodifiableList(advertised.values.map {
            if (it.id == pair?.driver || it.id == pair?.relay) it.copy(bound = true) else it
        })
        discovery = when {
            binding != null -> StemDiscovery.READY
            peers.isEmpty() -> StemDiscovery.UNAVAILABLE
            peers.size == 1 -> StemDiscovery.PARTIAL
            else -> StemDiscovery.MISMATCH
        }
    }

    private fun serviceInfo(id: Int, descriptor: SensorDescriptorLayout.Service?): StemService {
        val name = descriptor?.name?.takeIf { it in KNOWN_NAMES }
        val location = descriptor?.location?.takeIf { name != null && it in 1L..2L }?.toInt()
        return StemService(id, name, location)
    }

    private fun updateWearProvider(service: Int, descriptor: SensorDescriptorLayout.Service?): Boolean {
        val removed = wearLocations.remove(service) != null
        if (descriptor?.name != "ied" || !descriptor.accessory) return removed
        val location = descriptor.location ?: return removed
        if (location !in 1L..2L || !descriptor.hid.contentEquals(IED_DESCRIPTOR)) return removed
        wearLocations[service] = location.toInt()
        return true
    }

    private fun selectWear(): WearReader? {
        val provider = wearLocations.entries.singleOrNull() ?: return null
        if (provider.value != binding?.location) return null
        return WearReader(provider.key, ++generation)
    }

    private fun select(): StemBinding? {
        val driver = peers.entries.singleOrNull { it.value.driver } ?: return null
        val relay = peers.entries.singleOrNull { !it.value.driver } ?: return null
        if (driver.value.location != relay.value.location) return null
        return StemBinding(driver.key, relay.key, driver.value.location, ++generation)
    }

    fun clearForPrimary() {
        // Keep generation monotonic even if the new primary reuses both service numbers.
        retire(StemDiscovery.WAITING)
        catalogType = null
    }

    private fun retire(reason: StemDiscovery = StemDiscovery.INVALID) {
        spl.retire()
        host.retire()
        peers.clear()
        wearLocations.clear()
        wear = null
        advertised.clear()
        services = emptyList()
        discovery = reason
        binding = null
    }

    private fun identify(s: SensorDescriptorLayout.Service): Provider? {
        val location = s.location ?: return null
        if (!s.accessory || location !in 1L..2L) return null
        val hid = s.hid ?: return null
        val expected = when (s.name) {
            "drvcomm" -> DRIVER
            "neorelay" -> RELAY
            else -> return null
        }
        if (!MessageDigest.getInstance("SHA-256").digest(hid).contentEquals(expected)) return null
        return Provider(s.name == "drvcomm", location.toInt())
    }

    companion object {
        // The 9B47 service catalog only. Never display arbitrary dictionary strings.
        private val KNOWN_NAMES = setOf(
            "drvcomm", "ttr", "analytics", "actin", "kadabra", "mando", "ied", "neo", "neorelay",
            "comm", "accel", "gyro", "pdr", "activity", "cma", "devmotion6", "motion_alarms",
            "SPL0", "HostLibHID", "HeartRate",
        )
        private val IED_DESCRIPTOR =
            "0600ff0937a101850105200a0e0395017520b1020600ff0925a1010600ff092585027630058102c0c0".hexToByteArray()
        private val DRIVER = "0e6ad4fb956d68bc2daab261359a41f6b0f8a0e1cbb888098273333ccdfa5afc".hexToByteArray()
        private val RELAY = "798e8466ebb3aa66435042157e311675e86474bc73d8bd1d363cd59b7fd126b7".hexToByteArray()
    }
}

/** Serialized by RTBuddyManager. Only the canonical relay route contributes to the charts. */
internal class StemReports {
    private companion object { val REPLY_TYPES = setOf(1, 3) }
    private val catalog = StemCatalog()
    val spl get() = catalog.spl
    val host get() = catalog.host
    val binding get() = catalog.binding
    val wear get() = catalog.wear
    private val force = ArrayDeque<Int>()
    private val touch = ArrayDeque<Int>()
    private val trajectory = ArrayDeque<Int>()
    private val gestures = StemGestureRecorder()
    private var count = 0L
    private var lastAt = 0L
    private var subscribers = 0
    val observed get() = subscribers > 0
    @Volatile var window: WearWindow? = null

    fun subscribe() { subscribers++ }

    fun unsubscribe() {
        check(subscribers > 0)
        if (--subscribers == 0) clearSamples()
    }

    fun clearForPrimary() {
        catalog.clearForPrimary()
        clearSamples()
    }

    fun clearSamples() {
        wear?.clear()
        window?.bind(null)
        force.clear()
        touch.clear()
        trajectory.clear()
        gestures.clear()
        count = 0
        lastAt = 0
    }

    fun snapshot(nowMs: Long) = StemTelemetry(binding?.location, force.toList(), touch.toList(),
        trajectory.toList(), count, count > 0 && nowMs - lastAt in 0 until 1_000L,
        catalog.services.size, catalog.discovery, catalog.catalogType, services = catalog.services,
        wear = wear?.snapshot(nowMs), gestures = gestures.history, providerGeneration = binding?.generation)

    fun receive(data: SensorDataWX, payload: ByteArray, nowMs: Long, allowed: Boolean,
                gestureOwner: StemBinding? = null, splAllowed: Boolean = false) {
        val previous = binding
        catalog.receive(data)
        if (previous !== binding) clearSamples()
        window?.bind(wear)
        val stemInput = allowed && observed
        val splService = if (splAllowed && spl.observed) spl.service else null
        if (splService != null && data.anotherSensorStreamCount > 0) spl.packed(data, nowMs)
        val meter = host.run?.takeIf { it.owner === host.provider && data.logType in 0..7 }
        meter?.receive(data, payload, nowMs)
        if ((!stemInput && splService == null && meter == null) || payload.size <= 6) return
        if (data.hasCommand()) receiveInputs(payload, data.logType, nowMs, gestureOwner != null && gestureOwner === binding,
            stemInput, splService, meter)
        if (!stemInput) return
        if (data.unknownFields.hasField(11) && data.logType in REPLY_TYPES) {
            val reader = wear ?: return
            val pair = binding ?: return
            window?.reply(pair, reader, payload, nowMs) ?: reader.reply(payload, nowMs)
        }
    }

    // Generated SensorDataWX.command is singular. WX delivers *repeated* field 7 in the
    // same envelope (often native force, relay force, native touch, relay touch).
    private fun receiveInputs(bytes: ByteArray, type: Int, nowMs: Long, gesturesEnabled: Boolean,
                              stemInput: Boolean, splService: Int?, meter: HostLibMeter.Window?) {
        val input = CodedInputStream.newInstance(bytes, 6, bytes.size - 6)
        try {
            while (!input.isAtEnd) {
                val tag = input.readTag()
                if (tag == 0x3a) {
                    if (stemInput) window?.let { it.inputs++ }
                    val length = input.readUInt64()
                    if (length !in 0L..input.bytesUntilLimit.toLong()) return
                    val limit = input.pushLimit(length.toInt())
                    readInput(input, bytes, type, nowMs, gesturesEnabled, stemInput, splService, meter)
                    input.skipRawBytes(input.bytesUntilLimit)
                    input.popLimit(limit)
                } else if (!input.skipField(tag)) return
            }
        } catch (ignored: IOException) {
            // A malformed diagnostic submessage must never interrupt the rest of the sensor session.
            return
        }
    }

    private fun readInput(input: CodedInputStream, bytes: ByteArray, type: Int, nowMs: Long, gesturesEnabled: Boolean,
                          stemInput: Boolean, splService: Int?, meter: HostLibMeter.Window?) {
        if (input.readTag() != 8) return
        val service = input.readUInt64()
        val noise = splService?.toLong() == service && type in REPLY_TYPES
        val hostInput = meter?.takeIf { it.owner.id.toLong() == service }
        if (!stemInput && !noise && hostInput == null) return
        val reader = wear?.takeIf { it.service.toLong() == service }
        if (reader != null) window?.let { it.candidates++ }
        if (input.readTag() != 0x1a) return
        val length = input.readUInt64()
        if (length <= 0 || length != input.bytesUntilLimit.toLong()) return
        val size = length.toInt()
        val start = 6 + input.totalBytesRead
        if (hostInput != null) {
            hostInput.input(bytes, start, size, nowMs)
        } else if (noise) {
            spl.input(bytes, start, size, nowMs)
        } else if (reader != null && type in REPLY_TYPES) {
            val before = reader.reportCount
            reader.input(bytes, start, size, nowMs)
            if (reader.reportCount > before) window?.let { it.reports++ }
        } else if (type == 3 && service == binding?.relay?.toLong()) {
            recordRelay(bytes, start, size, nowMs, gesturesEnabled)
        }
    }

    private fun recordRelay(bytes: ByteArray, start: Int, size: Int, nowMs: Long, gesturesEnabled: Boolean) {
        val id = bytes[start].toInt() and 255
        fun signed(at: Int) = (bytes[start + at].toInt() and 255) or (bytes[start + at + 1].toInt() shl 8)
        when {
            id == 0xd1 -> if (!gesturesEnabled || !gestures.record(bytes, start, size)) return
            id == 0xd2 && size == 28 -> force.record(signed(12))
            id == 0xd4 && size == 94 -> recordTouch(Int.MIN_VALUE, signed(51))
            id == 0xd5 && size == 35 -> recordTouch(signed(32), Int.MIN_VALUE)
            id == 0xd6 && size == 70 -> recordTouch(signed(33), Int.MIN_VALUE)
            else -> return
        }
        count++
        lastAt = nowMs
    }

    private fun recordTouch(delta: Int, position: Int) {
        touch.record(delta)
        trajectory.record(position)
    }

    private fun ArrayDeque<Int>.record(value: Int) {
        if (size == 120) removeFirst()
        addLast(value)
    }
}
