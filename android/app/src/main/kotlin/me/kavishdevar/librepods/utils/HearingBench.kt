/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.utils

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.util.Log
import androidx.annotation.RequiresApi
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.sin
import kotlinx.coroutines.*
import me.kavishdevar.librepods.BuildConfig

/** Fixed out-of-ear signals only. No user audio, sensor commands, profile or volume changes. */
internal object HearingBench {
    private const val TAG = "LibrePodsMeter"
    private const val RATE = 48000
    private const val BLOCK = 480 * 2

    internal fun pulses(index: Int): FloatArray {
        require(index in 0..2)
        val peak = 10.0.pow(listOf(-66.0, -104.668527, -109.75)[index] / 20)
        val right = index == 2
        val hz = if (right) 6000 else 2000
        val offset = if (right) 0 else 239
        val samples = FloatArray(180 * BLOCK)
        repeat(3) { burst ->
            for (p in 1 until 9600 + 1681) {
                val i = 4800 + burst * 19200 + p - 1
                val ramp = minOf(p, 1681, 9600 + 1681 - p) / 1681.0
                samples[2 * (i + offset) + (if (right) 1 else 0)] =
                    (peak * ramp * sin(2 * PI * hz * (i + 1) / RATE)).toFloat()
            }
        }
        return samples
    }

    @RequiresApi(36)
    suspend fun run(context: Context, address: String, owns: () -> Boolean): Boolean {
        if (!BuildConfig.HEARING_BENCH) return false
        return withContext(Dispatchers.IO) {
            withTimeoutOrNull(26000) {
                MediaController.withFitVolume { measure(context.applicationContext, address, owns) }
            } == true
        }
    }

    @RequiresApi(36)
    private suspend fun measure(context: Context, address: String, owns: () -> Boolean): Boolean {
        val audio = context.getSystemService(AudioManager::class.java) ?: return false
        val target = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS).singleOrNull {
            EarTipFitPlayer.expectedRoute(it.type, it.address, address)
        } ?: return false
        val peer = address.split(':').map { it.toInt(16).toByte() }.toByteArray()
        val media = AudioManager.STREAM_MUSIC
        val level = audio.getStreamVolume(media)
        val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .setSpatializationBehavior(AudioAttributes.SPATIALIZATION_BEHAVIOR_NEVER).build()
        val lost = AtomicBoolean()
        fun ready() = !lost.get() && owns() && audio.mode == AudioManager.MODE_NORMAL &&
            audio.activeRecordingConfigurations.isEmpty() && !audio.isStreamMute(media) &&
            audio.getStreamVolume(media) == level &&
            audio.getAudioDevicesForAttributes(attributes).singleOrNull()?.id == target.id
        if (level <= 0 || !ready() || audio.isMusicActive) return false
        val client = NativeGameTransportClient.get(context)
        val query = client.query()
        val server = query.server?.takeIf { query.successful } ?: return false
        val signals = List(3, ::pulses)
        val silence = FloatArray(BLOCK)
        val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attributes).setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener { if (it < 0) lost.set(true) }.build()
        val minBytes = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_FLOAT)
        if (minBytes <= 0 || !ready() || audio.isMusicActive) return false
        val track = AudioTrack.Builder().setAudioAttributes(attributes)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(RATE).setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
            .setBufferSizeInBytes(maxOf(minBytes, BLOCK * 4 * 5)).setTransferMode(AudioTrack.MODE_STREAM).build()
        var armed = false
        var blocks = 0
        suspend fun write(data: FloatArray = silence, offset: Int = 0) {
            currentCoroutineContext().ensureActive()
            check(!lost.get() && owns())
            if (blocks++ % 5 == 0) check(ready())
            if (blocks > 15) check(track.routedDevices.singleOrNull()?.id == target.id)
            check(track.write(data, offset, BLOCK, AudioTrack.WRITE_BLOCKING) == BLOCK)
        }
        // Keep feeding silence while the control reply travels between processes.
        suspend fun command(op: Int) = coroutineScope {
            val reply = async { client.hearingBench(peer, op, server) }
            do { write() } while (!reply.isCompleted)
            val result = reply.await()
            val n = result.values.singleOrNull()
            Log.i(TAG, "command=$op status=" + result.status + " value=$n")
            check(result.successful && n != null)
            n
        }
        try {
            if (!track.setPreferredDevice(target) ||
                audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return false
            track.play()
            repeat(100) { write() }
            val initial = track.underrunCount
            Log.i(TAG, "ready frames=" + track.bufferSizeInFrames + " underruns=$initial")
            for (trial in 1..6) {
                armed = true
                check(command(trial) == 1L)
                val data = signals[(trial - 1) / 2]
                for (offset in data.indices step BLOCK) write(data, offset)
                check(command(0) in 150L..340L)
                armed = false
                repeat(12) { write() }
                check(track.underrunCount == initial)
            }
            Log.i(TAG, "complete underruns=" + (track.underrunCount - initial))
            return true
        } finally {
            runCatching { track.pause(); track.flush() }
            track.release()
            audio.abandonAudioFocusRequest(focus)
            if (armed) withContext(NonCancellable) { client.hearingBench(peer, 0, server) }
        }
    }
}
