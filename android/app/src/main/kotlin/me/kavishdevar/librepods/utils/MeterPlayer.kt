/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.utils

import android.content.Context
import android.media.*
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.RequiresApi
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import me.kavishdevar.librepods.BuildConfig
import me.kavishdevar.librepods.core.bluetooth.aacp.MeterFeed
import me.kavishdevar.librepods.core.bluetooth.aacp.MeterSource
import me.kavishdevar.librepods.utils.MeterPlan.CHUNK
import me.kavishdevar.librepods.core.devices.PlaybackMeterMode
import me.kavishdevar.librepods.utils.MeterPlan.Pattern
import me.kavishdevar.librepods.utils.MeterPlan.PERIOD
import me.kavishdevar.librepods.utils.MeterPlan.RATE

/** One private test, one media route. Never issue an absolute-volume command
 * directly. Compare Android's slider with fresh, peer-acknowledged values. */
@RequiresApi(36)
internal class MeterPlayer(
    context: Context, private val address: String, private val source: MeterSource,
    private val pattern: Pattern = Pattern.STANDARD, private val blindHalf: Int? = null,
    private val progress: (String) -> Unit,
) {
    private val app = context.applicationContext
    private val audio = checkNotNull(app.getSystemService(AudioManager::class.java))
    private val media = AudioManager.STREAM_MUSIC
    private val attr = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .setSpatializationBehavior(AudioAttributes.SPATIALIZATION_BEHAVIOR_NEVER).build()
    private val lost = AtomicBoolean()
    private var targetId = 0
    @Volatile private var routeLost = false
    private var stage = "Check that both buds are connected and all other audio is paused."
    var result = "No tones played."
        private set
    var restoration = "Volume untouched."
        private set
    var restored = false
        private set
    var csv: String? = null
        private set

    suspend fun run(feed: MeterFeed, mode: PlaybackMeterMode? = null) {
        if (!BuildConfig.HEARING_BENCH) return
        try {
            require((pattern == Pattern.MODE) == (mode != null))
            require(blindHalf == null || mode != null && blindHalf in 0..1)
            require(pattern == Pattern.STANDARD || source == MeterSource.BANDS)
            val done = MediaController.withFitVolume { compare(feed, mode) }
            if (done == null) result = "Volume controls busy."
        } catch (e: CancellationException) {
            result = "Comparison interrupted."
            throw e
        } catch (_: Exception) {
            result = "Stopped. $stage"
        }
    }

    private fun matches(device: AudioDeviceInfo) = device.id == targetId &&
        EarTipFitPlayer.expectedRoute(device.type, device.address, address)

    private fun selected(): Int? {
        if (routeLost || audio.isVolumeFixed || audio.isStreamMute(media) ||
            audio.mode != AudioManager.MODE_NORMAL || audio.getStreamMaxVolume(media) != 25) return null
        val route = audio.getAudioDevicesForAttributes(attr).singleOrNull() ?: return null
        return if (matches(route)) audio.getStreamVolume(media) else null
    }

    private suspend fun compare(feed: MeterFeed, mode: PlaybackMeterMode?) {
        val target = audio.getAudioDevicesForAttributes(attr).single()
        targetId = target.id
        check(matches(target) && !audio.isMusicActive && audio.activePlaybackConfigurations.isEmpty() &&
            audio.activeRecordingConfigurations.isEmpty() && selected() == MeterVolume.BASE)
        val client = NativeGameTransportClient.get(app)
        val peer = address.split(':').map { it.toInt(16).toByte() }.toByteArray()
        stage = "Could not verify the starting Bluetooth volume of 81/127."
        val server = checkNotNull(client.query().takeIf { it.successful }?.server)
        suspend fun snapshot() = client.volumeSnapshot(peer, server)
        val base = checkNotNull(snapshot())
        check(SystemClock.elapsedRealtime() - base.confirmedMs in 250L..300_000L)
        val volume = MeterVolume(base)
        val readings = MeterPlan.Readings(source, pattern)
        val silence = FloatArray(CHUNK * 2)
        val blocks = 2 * pattern.blocksPerHalf
        val cache = mutableMapOf<Pair<Int, Int>, FloatArray>()
        val tones = Array(blocks) { block ->
            val hz = pattern.hz(block)
            val db = pattern.db(block)
            if (hz == 0) null else cache.getOrPut(hz to db) { MeterPlan.tone(hz, db) }
        }
        stage = "No stable stereo route."
        val minBytes = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_FLOAT)
        check(minBytes > 0 && feed.drain() != null && !audio.isMusicActive && selected() == MeterVolume.BASE)
        val handler = Handler(Looper.getMainLooper())
        val stopCurrent = AtomicReference<(() -> Unit)?>(null)
        val modeHalf = blindHalf ?: 1
        val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(attr).setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener({ if (it < 0) {
                lost.set(true)
                stopCurrent.get()?.invoke()
            } }, handler).build()

        suspend fun restore() {
            if (mode?.canRestoreVolume == false) return
            if (volume.index == MeterVolume.BASE) return
            delay(350)
            val prior = snapshot() ?: return
            if (!volume.canRestore(prior, selected()) || !client.ownsServer(server)) return
            if (blindHalf != null && (!volume.matches(prior) || lost.get() || feed.drain() == null ||
                    audio.isMusicActive || audio.activeRecordingConfigurations.isNotEmpty() ||
                    audio.activePlaybackConfigurations.isNotEmpty())) return
            val issued = SystemClock.elapsedRealtime()
            audio.setStreamVolume(media, MeterVolume.BASE, 0)
            repeat(10) {
                delay(100)
                val p = snapshot() ?: return
                if (p.generation != base.generation) return
                if (selected() == MeterVolume.BASE && p.level == base.level && !p.pending &&
                    p.request == base.level && p.accepted == base.level && p.label in 0..15 &&
                    p.serial == prior.serial + 1 && p.confirmedMs >= issued) {
                    restored = true
                    restoration = "Restored 16/25 · AirPods confirmed 81/127."
                    return
                }
            }
        }

        // Each blind interval starts with its own silent track. One focus request and one
        // volume reservation span both tracks. Never clear a focus or route loss on restart.
        suspend fun playTrack(halves: IntRange): Long {
            val track = AudioTrack.Builder().setAudioAttributes(attr)
                .setAudioFormat(AudioFormat.Builder().setSampleRate(RATE).setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
                .setBufferSizeInBytes(maxOf(minBytes, CHUNK * 8 * 6)).setTransferMode(AudioTrack.MODE_STREAM).build()
            val stopped = AtomicBoolean()
            fun stop() = synchronized(track) {
                if (!stopped.getAndSet(true)) {
                    runCatching { track.setVolume(0f) }
                    runCatching { track.pause() }
                    runCatching { track.flush() }
                }
            }
            val routed = AtomicBoolean()
            fun onTarget() = track.routedDevices.singleOrNull()?.let(::matches) == true
            val routing = AudioRouting.OnRoutingChangedListener {
                synchronized(track) {
                    if (routed.get() && !stopped.get() && !runCatching { onTarget() }.getOrDefault(false)) {
                        routeLost = true
                        lost.set(true)
                        stop()
                    }
                }
            }
            var queued = 0
            var underruns = 0
            var lastCheck = 0L
            var lastBlock = -1
            var adjusting = false
            var preparing = blindHalf != null
            var endedAt = 0L

            suspend fun pump(half: Int = -1, start: Int = 0, proof: (() -> Boolean)? = null) {
                currentCoroutineContext().ensureActive()
                check(!lost.get() && !stopped.get() && track.playState == AudioTrack.PLAYSTATE_PLAYING)
                if (System.nanoTime() / 1_000_000 - lastCheck >= 20) {
                    val batch = checkNotNull(feed.drain()) { "Meter stopped" }
                    val at = track.playbackHeadPosition - start
                    val now = System.nanoTime() / 1_000_000
                    lastCheck = now
                    check(client.ownsServer(server) && audio.activeRecordingConfigurations.isEmpty() &&
                        audio.activePlaybackConfigurations.size <= 1)
                    val index = checkNotNull(selected())
                    if (!adjusting) check(index == volume.index)
                    if (routed.get() && !onTarget()) {
                        routeLost = true
                        error("Output changed")
                    }
                    if (half >= 0) {
                        check(track.underrunCount == underruns)
                        for (reading in batch) readings.add(half, at, now, reading)
                        if (at in 0 until pattern.frames) {
                            val block = pattern.blocksPerHalf * half + at / PERIOD
                            if (block != lastBlock) {
                                lastBlock = block
                                val hz = pattern.hz(block)
                                if (blindHalf != null) progress("Tone ${half + 1} of 2 · " +
                                    if (hz == 0) "Quiet" else "Listening…")
                                else progress("${block + 1} of $blocks · " + (if (hz == 0) "Quiet" else "$hz Hz") +
                                    " · ${MeterVolume.absolute(index)}/127")
                            }
                        }
                    }
                }
                val position = queued - start
                val tone = if (half >= 0 && position in 0 until pattern.frames)
                    tones[pattern.blocksPerHalf * half + position / PERIOD] else null
                val source = tone ?: silence
                val offset = if (tone == null) 0 else position % PERIOD * 2
                val count = 2 * when {
                    preparing -> MeterPlan.leadInWriteFrames(queued)
                    half < 0 -> CHUNK
                    else -> MeterPlan.writeFrames(position, (source.size - offset) / 2)
                }
                // At the cap let any outstanding ATT work finish. Never extend the
                // prefix or start a tone to compensate for a late reply.
                if (count == 0) {
                    delay(4)
                    return
                }
                if (tone != null) {
                    if (mode != null && half == modeHalf) check(proof?.invoke() == true)
                    check(!lost.get() && !stopped.get() && onTarget() && audio.getStreamVolume(media) == volume.index)
                }
                val n = track.write(source, offset, count, AudioTrack.WRITE_NON_BLOCKING)
                check(n >= 0 && n % 2 == 0)
                queued += n / 2
                delay(if (n == 0) 4 else 2)
            }

            // All IPC waits are between tones. Keep the stream open with digital zero.
            suspend fun <T> whileQuiet(action: suspend () -> T) = coroutineScope {
                val request = async { action() }
                do { pump() } while (!request.isCompleted)
                request.await()
            }

            suspend fun segment(half: Int, proof: (() -> Boolean)? = null) {
                check(volume.index == pattern.level(half))
                if (preparing) {
                    while (queued < MeterPlan.BLIND_LEAD_IN) pump()
                    check(MeterPlan.blindReady(queued, track.playbackHeadPosition, track.underrunCount))
                    preparing = false
                } else underruns = track.underrunCount
                val start = queued
                while (track.playbackHeadPosition - start < pattern.frames) pump(half, start, proof)
                // Include the final snapshot, any in-flight heartbeat and Off in the gap.
                endedAt = SystemClock.elapsedRealtime()
                check(track.underrunCount == underruns && volume.matches(whileQuiet { snapshot() }))
                if (blindHalf != null) check(readings.settledHalf(half))
            }

            suspend fun setLevel(index: Int) {
                stage = "The AirPods didn’t confirm the expected volume at $index/25."
                progress("Checking Bluetooth volume at $index/25…")
                val p = checkNotNull(whileQuiet { snapshot() })
                currentCoroutineContext().ensureActive()
                check(selected() == volume.index && onTarget() && !lost.get() && feed.drain() != null)
                volume.issue(index, p, SystemClock.elapsedRealtime())
                restoration = "Check the media volume before listening. Restoration unconfirmed."
                adjusting = true
                audio.setStreamVolume(media, index, 0)
                val accepted = whileQuiet {
                    withTimeoutOrNull(2200) {
                        repeat(12) {
                            delay(100)
                            val next = snapshot() ?: return@withTimeoutOrNull false
                            if (selected() == index && volume.confirm(next, SystemClock.elapsedRealtime()))
                                return@withTimeoutOrNull true
                        }
                        false
                    }
                }
                check(accepted == true)
                adjusting = false
                stage = "Playback, volume, sensor delivery or the connection changed."
            }

            fun owns() = !lost.get() && !stopped.get() && onTarget() && selected() == 9 &&
                audio.isMusicActive && client.ownsServer(server) && audio.activePlaybackConfigurations.size <= 1 &&
                audio.activeRecordingConfigurations.isEmpty()

            suspend fun measureMode(owner: PlaybackMeterMode) = coroutineScope {
                if (blindHalf == null) {
                    stage = "Couldn’t verify test mode, sensor updates or the playback route."
                    progress("Checking hearing-test mode…")
                }
                val waiting = launch { while (isActive) pump() }
                try {
                    owner.run(::owns, ::stop) { proof ->
                        try {
                            waiting.cancelAndJoin()
                            check(volume.matches(whileQuiet { snapshot() }))
                            segment(modeHalf, proof)
                        } catch (e: Exception) {
                            // Do not wait for a blocking ATT heartbeat before silencing a cancelled tone.
                            stop()
                            throw e
                        }
                    }
                } finally {
                    waiting.cancelAndJoin()
                }
            }

            stopCurrent.set(::stop)
            try {
                check(track.setPreferredDevice(target))
                track.addOnRoutingChangedListener(routing, handler)
                check(!lost.get())
                track.play()
                val until = SystemClock.elapsedRealtime() + 2000
                while (!onTarget() || track.playbackHeadPosition < RATE / 2) {
                    check(SystemClock.elapsedRealtime() < until)
                    pump()
                }
                routed.set(true)
                for (half in halves) {
                    val index = pattern.level(half)
                    if (volume.index != index) setLevel(index)
                    else if (blindHalf != null) check(volume.matches(whileQuiet { snapshot() }))
                    if (mode != null && half == modeHalf) measureMode(mode)
                    else {
                        if (blindHalf != null) {
                            val owner = checkNotNull(mode)
                            check(whileQuiet { withContext(Dispatchers.IO) { owner.verifyOff(::owns) } })
                            check(volume.matches(whileQuiet { snapshot() }))
                        }
                        segment(half)
                    }
                }
                if (blindHalf != null) check(track.underrunCount == 0)
            } finally {
                stop()
                stopCurrent.set(null)
                runCatching { track.removeOnRoutingChangedListener(routing) }
                if (blindHalf != null) track.release() else runCatching { track.release() }
            }
            return endedAt
        }

        fun publish() {
            val levels = if (mode == null) "46 and 61" else "46"
            result = "Received ${readings.count()} readings at $levels/127. No AudioTrack underruns in the measured blocks."
            csv = readings.csv()
        }

        val finalEnd = try {
            check(audio.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED)
            if (blindHalf == null) {
                playTrack(0..1)
                publish()
                null
            } else {
                val firstEnd = playTrack(0..0)
                fun idle() = mode?.canRestoreVolume == true && !lost.get() && selected() == 9 &&
                    client.ownsServer(server) && !audio.isMusicActive && audio.activePlaybackConfigurations.isEmpty() &&
                    audio.activeRecordingConfigurations.isEmpty() && feed.drain() != null
                MeterTail.await(firstEnd, SystemClock::elapsedRealtime) {
                    check(idle() && volume.matches(snapshot()) && selected() == 9 && !lost.get() && feed.drain() != null)
                }
                check(idle())
                currentCoroutineContext().ensureActive()
                playTrack(1..1)
            }
        } finally {
            try {
                withContext(NonCancellable) {
                    runCatching { withTimeoutOrNull(3500) { restore() } }
                }
            } finally {
                runCatching { audio.abandonAudioFocusRequest(focus) }
            }
        }
        if (finalEnd != null) {
            // Restoration starts immediately after track cleanup, even on a missed deadline.
            check(restored)
            MeterTail.await(finalEnd, SystemClock::elapsedRealtime)
            publish()
        }
    }
}
