/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import com.google.protobuf.CodedInputStream
import java.io.IOException
import java.security.MessageDigest
import me.kavishdevar.librepods.core.bluetooth.aacp.rtbuddy.proto.SensorDataWX

/** Integer sensor codes and host monotonic arrival time. No audio or Bluetooth payload. */
data class MeterReading(
    val atMs: Long, val codes: IntArray, val extra: IntArray = intArrayOf(),
    val history60: Int? = null, val history61: Int? = null,
)

/** Separate timers share a cache and a service-level SET reply. Never run both at once. */
enum class MeterSource(val feature: Int, val intervalMs: Int) {
    BANDS(1, 200), FAST(2, 50)
}

/** Only valid for the duration of a private comparison. Null means stop immediately. */
fun interface MeterFeed { fun drain(): List<MeterReading>? }

/** 9B47 HostLibHID. The firmware can repeat cached data, even while the timer is running.
 * Count changes in each bank independently. These integer codes have no verified SPL reference. */
internal class HostLibMeter {
    class Provider(val id: Int) {
        // This provider uses milliseconds. 1000 is a placeholder command, not 1 Hz.
        fun timer(on: Boolean, source: MeterSource = MeterSource.BANDS) = byteArrayOf(
            0x42, 11, 8, id.toByte(), 16, 2, 26, 5,
            source.feature.toByte(), if (on) source.intervalMs.toByte() else 0, 0, 0, 0)
    }
    private val providers = mutableMapOf<Int, Provider>()
    val provider get() = providers.values.singleOrNull()
    var run: Window? = null

    fun announce(id: Int, s: SensorDescriptorLayout.Service?) {
        providers.remove(id)
        if (s?.name == "HostLibHID" && s.accessory && s.maxReportSize == 70L && s.hid?.size == 313 &&
            MessageDigest.getInstance("SHA-256").digest(s.hid).contentEquals(DIGEST)) {
            providers[id] = Provider(id)
        }
    }

    fun retire() = providers.clear()

    // The WAX stream flag can change the outer header while keeping the entire
    // field 7 intact. Accept one exact input or a small batch of same-provider
    // three-byte reports from the 32-byte fast queue. Validate the entire
    // rejected WX frame. Never send these bytes back to the shared sensor parser.
    fun inspectRejectedFrame(frame: ByteArray, now: Long) {
        val active = run ?: return
        if (active.owner !== provider || (frame.size !in 88..95 && frame.size !in 20..46) ||
            frame[6].toInt() != 0 || frame[7].toInt() != 0 || frame[8].toInt() != 16 || frame[9].toInt() != 0 ||
            frame[10].toInt() != frame.size - 12 || frame[11].toInt() != 0) return
        val stream = CodedInputStream.newInstance(frame, 12, frame.size - 12)
        try {
            var tag = stream.readTag()
            if (tag == 8) {
                if (stream.readUInt64() !in 0..16383L) return
                tag = stream.readTag()
            }
            val type = if (tag == 16) stream.readUInt64().also { tag = stream.readTag() } else 0L
            if (type !in 0..7L || tag != 58) return
            val length = stream.readUInt64()
            if (length != 74L && length != 7L && length != 6L) return
            if (stream.readTag() != 8 || stream.readUInt64() != active.owner.id.toLong() ||
                stream.readTag() != 26 || stream.readUInt64() != length - 4) return
            val size = length.toInt() - 4
            val start = 12 + stream.totalBytesRead
            var tail = frame.size - start - size
            var count = 1
            while (type == 7L && size == 3 && tail >= 9 && count < 3) {
                val next = frame.size - tail
                if (frame[next].toInt() != 58 || frame[next + 1].toInt() != 7 ||
                    frame[next + 2].toInt() != 8 || frame[next + 3].toInt() != active.owner.id ||
                    frame[next + 4].toInt() != 26 || frame[next + 5].toInt() != 3 ||
                    frame[next + 6].toInt() != 3 || frame[next + 8].toInt() !in 0..3) return
                count++
                tail -= 9
            }
            if (tail != 0 && !(tail == 2 && type >= 4)) return
            val id = frame[start].toInt()
            if (size == 70 && id != 1 || size == 3 && id != 3 || size == 2 && id != 2 && id != 4) return
            if (size == 3 && frame[start + 2].toInt() !in 0..3) return
            active.recovered(type.toInt(), tail, frame[frame.lastIndex] == (-1).toByte() &&
                frame[frame.lastIndex - 1] == (-1).toByte())
            repeat(count) { active.input(frame, start + it * 9, size, now) }
        } catch (_: IOException) {
            // Unrecognized data stays rejected.
        }
    }

    class Window(val owner: Provider, collect: Boolean = false, val source: MeterSource = MeterSource.BANDS) {
        var attempted = false
        var started = false
        var stopping = false
        var stopped = false
        var passive = 0
        private var seenFast = 0
        private var changesFast = 0
        private var lastFast = -1
        private var recovered = 0
        private var recoveredTypes = 0
        private var trailers = 0
        private var endsInFFFF = 0
        private val readings = if (collect) ArrayList<MeterReading>() else null
        private var overflow = false

        fun recovered(type: Int, tail: Int, endsFF: Boolean) {
            recovered++
            recoveredTypes = recoveredTypes or (1 shl type)
            if (tail == 2) trailers++
            if (endsFF) endsInFFFF++
        }

        fun healthy(now: Long) = started && !stopping && startStatus == 0L && reports >= 2 &&
            lastAt > firstAt && now - lastAt in 0..(source.intervalMs * 6L) &&
            !overflow && cached == 0 && rejected == 0

        fun confirmedStop() = started && startStatus == 0L && stopped && stopStatus == 0L

        fun drain() = readings?.let { queue -> queue.toList().also { queue.clear() } }
        private var envelopes = 0
        private var large = 0
        private var parseFailures = 0
        private var types = 0
        private var late = 0
        private var rejected = 0
        private var cached = 0
        private var reports = 0
        private var changesA = 0
        private var changesB = 0
        private val lowest = IntArray(16) { Int.MAX_VALUE }
        private val highest = IntArray(16) { Int.MIN_VALUE }
        private var firstAt = 0L
        private var lastAt = 0L
        private var startStatus: Long? = null
        private var stopStatus: Long? = null
        private var deviceStatus: Int? = null
        private val last = ByteArray(32)

        // Keep only counts for the active window. A 70-byte HID input needs a
        // WX body of at least 74 bytes in the packed or 76 in the tagged form.
        fun noteFrame(length: Int, failed: Boolean) {
            if (!started || stopping) return
            envelopes++
            if (length >= 12 + 74) large++
            if (failed) parseFailures++
        }

        fun receive(data: SensorDataWX, payload: ByteArray, now: Long) {
            if (started && !stopping) types = types or (1 shl data.logType)
            if (data.hasStartAck()) { // field 9 is also the WX SET reply
                val reply = StemReply.parse(payload)
                if (reply?.service == owner.id && reply.report == null) {
                    if (stopping) stopStatus = reply.status else if (started) startStatus = reply.status
                }
            }
            for (record in data.anotherSensorStreamList) {
                if (record.size() >= 2 && record.byteAt(0).toInt() == owner.id && record.byteAt(1).toInt() == 0)
                    input(record.toByteArray(), 2, record.size() - 2, now)
            }
        }

        fun input(b: ByteArray, offset: Int, size: Int, at: Long) {
            if (size < 1 || offset !in 0..b.size - size) { rejected++; return }
            fun u(i: Int) = b[offset + i].toInt() and 255
            val fast = size == 3 && u(0) == 3 && u(2) <= 3
            if (fast && !stopping) seenFast++
            if (!started) { passive++; return }
            if (stopping) { late++; return }
            if (size == 2 && u(0) == source.feature * 2) deviceStatus = u(1)
            if (source == MeterSource.FAST) {
                if (!fast) { rejected++; return }
                if (lastFast != -1 && lastFast != u(1)) changesFast++
                lastFast = u(1)
                if (readings != null) enqueue(MeterReading(at, intArrayOf(), intArrayOf(lastFast, u(2))))
                if (reports++ == 0) firstAt = at
                lastAt = at
                return
            }
            if (size != 70 || u(0) != 1 || (u(1) != 0x1b && u(1) != 0xfe)) {
                rejected++
                return
            }
            if (u(66) == 255 && u(67) == 255) { cached++; return }
            val codes = readings?.let { IntArray(16) }
            for (i in lowest.indices) {
                val code = u(21 + 2 * i) + (u(22 + 2 * i) shl 8) - 32768
                codes?.set(i, code)
                lowest[i] = minOf(lowest[i], code)
                highest[i] = maxOf(highest[i], code)
            }
            if (codes != null) {
                // Preserve unsigned codes. A low byte can wrap, and neither its signedness
                // nor its pressure reference has been established on live hardware.
                enqueue(MeterReading(at, codes, intArrayOf(u(5), u(6), u(2), u(65), u(8), u(9)), u(60), u(61)))
            }
            if (reports++ == 0) firstAt = at else {
                if ((0..15).any { last[it] != b[offset + 21 + it] }) changesA++
                if ((16..31).any { last[it] != b[offset + 21 + it] }) changesB++
            }
            b.copyInto(last, 0, offset + 21, offset + 53)
            lastAt = at
        }

        private fun enqueue(reading: MeterReading) {
            val queue = readings ?: return
            if (queue.size >= 32) overflow = true else queue.add(reading)
        }

        private fun spread(bank: IntRange) = bank.joinToString(" ") { (highest[it] - lowest[it]).toString() }

        fun summary() = "WX ${owner.id} · start $started / stop $stopped · SET status ${startStatus ?: "?"}/${stopStatus ?: "?"}\n" +
            "$reports candidates in ${lastAt - firstAt} ms · changes A $changesA / B $changesB\n" +
            "$cached stale markers · $rejected other · $late after stop · HID status ${deviceStatus ?: "none"} · $recovered outside normal parser\n" +
            "WX frames $envelopes · large $large · rejected $parseFailures · types 0x${types.toString(16)}" +
            "\nRecovered types 0x${recoveredTypes.toString(16)} · two-byte tails $trailers · FF FF endings $endsInFFFF" +
            "\nInput 3 seen $seenFast · changes $changesFast" +
            if (reports > 0 && source == MeterSource.BANDS) "\nCode ranges A ${spread(0..7)}\nCode ranges B ${spread(8..15)}"
            else if (deviceStatus == 2) "\nThe reporting AirPod did not detect in-ear wear."
            else ""
    }

    private companion object {
        val DIGEST = "9abbabe42f5984d7852f7d4ea792d723b735163b3e59197126c79c4b93bb4052".hexToByteArray()
    }
}
