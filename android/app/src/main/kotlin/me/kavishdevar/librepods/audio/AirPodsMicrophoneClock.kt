/* Copyright (C) 2026 LibrePods contributors; GPL-3.0-or-later. */
package me.kavishdevar.librepods.audio

/** Timing of the current decoder's PCM output, not the microphone's physical sampling rate.
 * Pro 3 yields 480 decoded samples per 7.5 ms AU. Firmware describes the requested
 * uplink as 24 kHz/180 samples; the decoder's spectral interpretation still needs validation.
 */
object AirPodsMicrophoneClock {
    // Sample rate in the ASC supplied to Android's decoder.
    const val CODING_RATE = 48_000
    const val DECODED_PCM_RATE = 64_000
    const val SAMPLES_PER_UNIT = 480
    fun presentationTimeUs(frames: Long): Long = frames * 1_000_000 / DECODED_PCM_RATE

    // The mute boundary counts submitted AUs. A decoder may split or batch their output,
    // but excess samples would move old speech beyond that boundary.
    internal fun checkOutput(decodedFrames: Long, nextFrames: Int, submittedFrames: Long) {
        check(nextFrames > 0 && nextFrames <= submittedFrames - decodedFrames) {
            "AAC-ELD decoder returned more PCM than submitted"
        }
    }
}

/** Aggregate timing only. Device-counter units remain unverified and never alter decoded samples. */
internal class MicrophoneClockStats(private val captureStartedNs: Long) {
    data class Snapshot(val firstPacketMs: Long, val warmupMs: Long, val steadyMs: Long,
        val accessUnits: Long, val decodedFrames: Long, val decodedOutputHz: Long,
        val timestampTicks: Long, val timestampIntervals: Long, val repeats: Long, val backwards: Long)

    private var firstPacketNs: Long? = null
    private var anchorNs: Long? = null
    private var lastArrivalNs = 0L
    private var accessUnits = 0L
    private var decodedFrames = 0L
    private var anchorUnits = 0L
    private var anchorFrames = 0L
    private var lastTimestamp: Long? = null
    private var ticks = 0L
    private var intervals = 0L
    private var repeats = 0L
    private var backwards = 0L

    fun packet(timestamps: List<Long>, receivedNs: Long, frames: Long) {
        val first = firstPacketNs ?: receivedNs.also { firstPacketNs = it }
        require(receivedNs >= first && receivedNs >= lastArrivalNs && frames >= decodedFrames)
        lastArrivalNs = receivedNs
        accessUnits += timestamps.size
        decodedFrames = frames
        if (anchorNs == null) {
            if (receivedNs - first >= 1_000_000_000) {
                anchorNs = receivedNs
                anchorUnits = accessUnits
                anchorFrames = frames
                lastTimestamp = timestamps.lastOrNull()
            }
            return
        }
        for (timestamp in timestamps) {
            lastTimestamp?.let { previous ->
                val delta = (timestamp - previous) and 0xffff_ffffL
                when {
                    delta == 0L -> repeats++
                    delta <= 0x7fff_ffffL -> { ticks += delta; intervals++ }
                    else -> backwards++
                }
            }
            lastTimestamp = timestamp
        }
    }

    fun snapshot(): Snapshot? {
        val first = firstPacketNs ?: return null
        val anchor = anchorNs ?: return null
        val elapsed = lastArrivalNs - anchor
        if (elapsed < 1_000_000_000) return null
        val frames = decodedFrames - anchorFrames
        return Snapshot((first - captureStartedNs) / 1_000_000, (anchor - first) / 1_000_000,
            elapsed / 1_000_000, accessUnits - anchorUnits, frames, frames * 1_000_000_000 / elapsed,
            ticks, intervals, repeats, backwards)
    }
}
