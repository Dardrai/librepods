/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import me.kavishdevar.librepods.core.bluetooth.aacp.rtbuddy.proto.SensorDataWX
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.math.log10

/** A snapshot of one SPL0 provider. Missing data never represents silence. */
data class SplNoise(
    val service: Int? = null,
    val primaryGeneration: Long = 0,
    val primaryRole: Int? = null,
    val providerGeneration: Long = 0,
    val received: Long = 0,
    val rejected: Long = 0,
    val ageMs: Long? = null,
    val bandsDb: List<Double> = emptyList(),
    val instantaneousDbA: Double? = null,
    val stationaryDbA: Double? = null,
    val toneNoiseDb: Double? = null,
    val spectrumDb: List<Double> = emptyList(),
    val room: RoomLevel? = null,
    val elevatedHz: List<Int> = emptyList(),
    val possibleHz: List<Int> = emptyList(),
    val playbackCheckSpent: Boolean = false,
) {
    internal fun sameProvider(other: SplNoise) = service != null && primaryRole != null &&
        service == other.service && primaryGeneration == other.primaryGeneration &&
        providerGeneration == other.providerGeneration && primaryRole == other.primaryRole
}

/** Owned by a single WX catalog. Parse only while a viewer is attached, under the sensor monitor. */
internal class SplReports {
    private val providers = mutableSetOf<Int>()
    var generation = 0L
        private set
    private var observers = 0
    private var received = 0L
    private var rejected = 0L
    private var lastAt: Long? = null
    private val powers = FloatArray(8)
    private val room = SplRoom()
    private val interference = SplInterference()
    private var lastSequence = -1
    private var latest = SplNoise()
    val service get() = providers.singleOrNull()
    val observed get() = observers > 0

    fun announce(id: Int, entry: SensorDescriptorLayout.Service?) {
        val replaced = providers.remove(id)
        val matches = entry?.name == "SPL0" && entry.accessory && entry.maxReportSize == 57L &&
            entry.hid?.size == 33 && MessageDigest.getInstance("SHA-256").digest(entry.hid).contentEquals(HID_SHA256)
        if (matches) providers.add(id)
        if (matches || replaced) {
            generation++
            clearSamples()
        }
    }

    fun retire() {
        providers.clear()
        clearSamples()
    }

    fun clearSamples() {
        received = 0
        rejected = 0
        resetAnalysis()
    }

    // Keep diagnostic counts across a silent check. Never carry the previous window's verdict.
    fun resetAnalysis() {
        lastAt = null
        lastSequence = -1
        latest = SplNoise()
        room.reset()
        interference.reset()
    }

    fun packed(data: SensorDataWX, now: Long) {
        val id = service ?: return
        if (data.logType != 1 && data.logType != 3 && data.logType != 5 && data.logType != 7) return
        for (record in data.anotherSensorStreamList) {
            if (record.size() < 2 || record.byteAt(0).toInt() != id || record.byteAt(1).toInt() != 0) continue
            if (record.size() != 59) reject() else input(record.toByteArray(), 2, 57, now)
        }
    }

    private fun reject() {
        rejected++
        resetAnalysis()
    }

    fun input(bytes: ByteArray, offset: Int, size: Int, now: Long) {
        if (size != 57 || offset !in 0..bytes.size - size) return reject()
        val input = ByteBuffer.wrap(bytes, offset, size).order(ByteOrder.LITTLE_ENDIAN)
        // 9B47 input 1, version 1, rolling sequence at 3..4, and a 44-byte block.
        if (input.get().toInt() != 1 || input.short.toInt() != 1 || input.getInt(offset + 5) != 0x002c0000)
            return reject()
        val sequence = input.short.toInt() and 0xffff
        input.position(offset + 9)
        for (i in powers.indices) {
            val power = input.float
            if (!power.isFinite() || power <= 0f) return reject()
            powers[i] = power
        }
        // Byte 41 is masking noise. On 9B47 the local estimate can be replaced
        // by a rounded peer value. The report identifies neither ear nor frequency.
        // A disabled value and a rounded zero are indistinguishable here.
        val tone = input.float.toDouble().takeIf { it.isFinite() && it != 0.0 && it != -128.0 }
        val instant = input.float.toDouble()
        val steady = input.float.toDouble()
        if (!instant.isFinite() || !steady.isFinite() || instant <= -128 || steady <= -128) return reject()
        received++
        val bands = powers.map { 10 * log10(it.toDouble()) }
        // Repeated WX envelopes can contain the same input. Count wire records separately
        // from observations. An exact replay must not keep an old verdict alive.
        if (sequence == lastSequence && bands == latest.bandsDb &&
            instant == latest.instantaneousDbA && steady == latest.stationaryDbA && tone == latest.toneNoiseDb) return
        if (lastAt?.let { now - it !in 0L until FRESH_MS } == true) resetAnalysis()
        lastSequence = sequence
        lastAt = now
        room.update(bands, instant, steady, now)
        interference.update(powers)
        val qualified = room.level != null
        latest = SplNoise(
            bandsDb = bands, instantaneousDbA = instant, stationaryDbA = steady, toneNoiseDb = tone,
            spectrumDb = room.spectrumDb, room = room.level,
            elevatedHz = if (qualified) interference.elevatedHz else emptyList(),
            possibleHz = if (qualified) interference.possibleHz else emptyList(),
        )
    }

    fun snapshot(owner: StemRoute.Primary, now: Long): SplNoise {
        val age = lastAt?.let { now - it }
        val sample = if (age != null && age in 0L until FRESH_MS) latest else SplNoise()
        return sample.copy(service = service, primaryGeneration = owner.generation, primaryRole = owner.role,
            providerGeneration = generation, received = received, rejected = rejected, ageMs = age)
    }

    fun observe(lock: Any, read: () -> SplNoise?): Flow<SplNoise> = flow {
        synchronized(lock) { observers++ }
        try {
            while (true) {
                val value = synchronized(lock) { read() } ?: break
                emit(value)
                delay(100)
            }
            emit(SplNoise())
        } finally {
            synchronized(lock) { if (--observers == 0) clearSamples() }
        }
    }.distinctUntilChanged().flowOn(Dispatchers.Default)

    private companion object {
        const val FRESH_MS = 1_000L
        val HID_SHA256 = "9fb0def71845b99c6bf1d762b8ff90c8fad049b3d5507c0256aaa757e0fbcdb9".hexToByteArray()
    }
}
