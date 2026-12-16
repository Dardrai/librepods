/* Copyright (C) 2026 LibrePods contributors; GPL-3.0-or-later.
 * AAC-ELD configuration follows LibrePods' Android rewrite and NTPods. */
package me.kavishdevar.librepods.audio

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.SystemClock
import java.nio.ByteBuffer

internal interface MicrophoneDecoder : AutoCloseable {
    val decodedFrames: Long
    fun decode(unit: ByteArray, shouldStop: () -> Boolean)
    fun drain()
    fun finish(shouldStop: () -> Boolean)
}

/** One decoder per capture session. All operations belong to its worker thread. */
internal class EldDecoder(
    private val onFormat: (PcmFormat) -> Unit,
    private val onPcm: (ByteArray, Long) -> Unit,
) : MicrophoneDecoder {
    private val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
    private val info = MediaCodec.BufferInfo()
    private var format: PcmFormat? = null
    private var queuedSamples = 0L
    private var ended = false
    override var decodedFrames = 0L
        private set

    init {
        try {
            val input = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, AirPodsMicrophoneClock.CODING_RATE, 1)
            input.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectELD)
            input.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            input.setByteBuffer("csd-0", ByteBuffer.wrap(byteArrayOf(0xf8.toByte(), 0xe6.toByte(), 0x30, 0)))
            // This decoder configuration yields 480 samples per 7.5 ms AU. Its effective
            // 64 kHz PCM output rate does not establish the microphone's physical rate.
            codec.configure(input, null, null, 0)
            codec.start()
        } catch (e: Exception) {
            codec.release()
            throw e
        }
    }

    override fun decode(unit: ByteArray, shouldStop: () -> Boolean) {
        require(unit.isNotEmpty() && unit.size <= 255)
        val index = inputIndex(shouldStop) ?: return
        val input = checkNotNull(codec.getInputBuffer(index)) { "Missing decoder input buffer" }
        input.clear()
        check(input.remaining() >= unit.size) { "AAC-ELD input buffer too small" }
        input.put(unit)
        codec.queueInputBuffer(index, 0, unit.size, inputTimeUs(), 0)
        queuedSamples += AirPodsMicrophoneClock.SAMPLES_PER_UNIT
        drain()
    }

    private fun inputTimeUs() = queuedSamples * 1_000_000 / AirPodsMicrophoneClock.CODING_RATE

    private fun inputIndex(shouldStop: () -> Boolean): Int? {
        val deadline = SystemClock.elapsedRealtime() + 500
        while (!shouldStop()) {
            val index = codec.dequeueInputBuffer(10_000)
            if (index >= 0) return index
            drain()
            check(SystemClock.elapsedRealtime() < deadline) { "AAC-ELD decoder input stalled" }
        }
        return null
    }

    override fun finish(shouldStop: () -> Boolean) {
        if (queuedSamples == 0L) return
        val index = inputIndex(shouldStop) ?: return
        codec.queueInputBuffer(index, 0, 0, inputTimeUs(), MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        while (!ended && !shouldStop()) drainOutput(10_000)
    }

    override fun drain() = drainOutput(0)

    private fun drainOutput(waitUs: Long) {
        while (!ended) {
            val index = codec.dequeueOutputBuffer(info, waitUs)
            when {
                index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val output = codec.outputFormat
                    val encoding = if (output.containsKey(MediaFormat.KEY_PCM_ENCODING))
                        output.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
                    check(encoding == AudioFormat.ENCODING_PCM_16BIT) { "Decoder did not produce PCM16" }
                    check(output.getInteger(MediaFormat.KEY_SAMPLE_RATE) == AirPodsMicrophoneClock.CODING_RATE) {
                        "Unexpected AAC-ELD coding rate"
                    }
                    val next = PcmFormat(AirPodsMicrophoneClock.DECODED_PCM_RATE, output.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
                    check(next.channels == 1) { "Microphone decoder did not produce mono" }
                    check(format == null || format == next) { "Microphone format changed during capture" }
                    format = next
                    onFormat(next)
                }
                index >= 0 -> {
                    try {
                        ended = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) {
                            val current = checkNotNull(format) { "PCM arrived before output format" }
                            check(info.size % current.frameSize == 0) { "Unaligned decoder PCM" }
                            val frames = info.size / current.frameSize
                            AirPodsMicrophoneClock.checkOutput(decodedFrames, frames, queuedSamples)
                            val output = checkNotNull(codec.getOutputBuffer(index))
                            check(info.offset >= 0 && info.size <= output.capacity() - info.offset)
                            output.position(info.offset)
                            output.limit(info.offset + info.size)
                            val bytes = ByteArray(info.size)
                            output.get(bytes)
                            val timestamp = AirPodsMicrophoneClock.presentationTimeUs(decodedFrames)
                            decodedFrames += frames
                            onPcm(bytes, timestamp)
                        }
                    } finally {
                        codec.releaseOutputBuffer(index, false)
                    }
                }
                else -> return
            }
            if (waitUs != 0L) return // Check the recording deadline between output buffers.
        }
    }

    override fun close() {
        try { codec.stop() } finally { codec.release() }
    }
}
