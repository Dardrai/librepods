/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.audio

/** One session of dequeued microphone bundles. No absolute clocks, identifiers or PCM. */
data class MicrophoneTiming(
    val packets: Long,
    val fourUnitPackets: Long,
    val maxWaitUs: Long,
    val longestInterval: Interval?,
    val header: Steps,
    val withinPacket: Steps,
    val acrossPackets: Steps,
) {
    /** Paired observations at the single widest gap between callbacks. */
    data class Interval(val ingressUs: Long, val headerStep: Int, val boundaryStep: Int, val waitUs: Long)

    data class Steps(
        val count: Long,
        val nominal: Long,
        val repeats: Long,
        val backwards: Long,
        val maxForward: Int,
        val forwardTotal: Long,
    )
}

/** Decoder-worker only. Statistics include startup and are never fed back to the decoder or controller. */
internal class MicrophoneTimingRecorder {
    private class Clock(private val nominalStep: Int) {
        private var count = 0L
        private var nominal = 0L
        private var repeats = 0L
        private var backwards = 0L
        private var maxForward = 0
        private var total = 0L

        fun observe(step: Int) {
            count++
            when {
                step == 0 -> repeats++
                step < 0 -> backwards++
                else -> {
                    if (step == nominalStep) nominal++
                    maxForward = maxOf(maxForward, step)
                    total += step
                }
            }
        }

        fun snapshot() = MicrophoneTiming.Steps(count, nominal, repeats, backwards, maxForward, total)
    }

    private val header = Clock(30)
    private val within = Clock(180)
    private val across = Clock(180)
    private var packets = 0L
    private var fourUnitPackets = 0L
    private var lastHeader = 0L
    private var lastArrivalNs = 0L
    private var lastPosition = 0L
    private var maxWaitUs = 0L
    private var longest: MicrophoneTiming.Interval? = null

    fun record(units: List<MicrophonePacket.AccessUnit>, packetClock: Long, receivedNs: Long, dequeuedNs: Long) {
        if (units.isEmpty()) return
        val waitUs = (dequeuedNs - receivedNs).coerceAtLeast(0L) / 1_000
        maxWaitUs = maxOf(maxWaitUs, waitUs)
        if (packets > 0) {
            val ingressUs = (receivedNs - lastArrivalNs).coerceAtLeast(0L) / 1_000
            // Narrowing the difference gives a signed modular step across unsigned 32-bit wrap.
            val headerStep = (packetClock - lastHeader).toInt()
            val boundaryStep = (units.first().timestamp - lastPosition).toInt()
            header.observe(headerStep)
            across.observe(boundaryStep)
            if (ingressUs > (longest?.ingressUs ?: -1L)) {
                longest = MicrophoneTiming.Interval(ingressUs, headerStep, boundaryStep, waitUs)
            }
        }
        for (i in 1 until units.size) within.observe((units[i].timestamp - units[i - 1].timestamp).toInt())
        packets++
        if (units.size == 4) fourUnitPackets++
        lastArrivalNs = receivedNs
        lastPosition = units.last().timestamp
        lastHeader = packetClock
    }

    fun snapshot(): MicrophoneTiming? = if (packets == 0L) null else MicrophoneTiming(
        packets, fourUnitPackets, maxWaitUs, longest, header.snapshot(), within.snapshot(), across.snapshot()
    )
}
