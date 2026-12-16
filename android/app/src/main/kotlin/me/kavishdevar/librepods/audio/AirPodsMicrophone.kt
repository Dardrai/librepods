/* Copyright (C) 2026 LibrePods contributors; GPL-3.0-or-later. */
package me.kavishdevar.librepods.audio

import android.bluetooth.BluetoothSocket
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import me.kavishdevar.librepods.core.bluetooth.aacp.AACPManager
import me.kavishdevar.librepods.utils.calculateLevel
import java.io.File
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

enum class MicrophonePhase { IDLE, STARTING, CAPTURING, STOPPING, RECOVERING, ERROR }

data class MicrophoneState(
    val phase: MicrophonePhase = MicrophonePhase.IDLE,
    val generation: Long = 0,
    val message: String = "",
    val format: PcmFormat? = null,
    val file: File? = null,
    val pcmDurationMs: Long = 0,
    val wallDurationMs: Long = 0,
    val level: Float = 0f,
    val receivedPackets: Long = 0,
    val decodedFrames: Long = 0,
)

/** AACP acquisition and session-owned decoding for Recorder or an explicit live consumer. */
class AirPodsMicrophone internal constructor(
    private val aacp: AACPManager,
    private val outputDirectory: File,
    private val onRecoveryRequired: (Long) -> Unit,
    private val decoderFactory: ((PcmFormat) -> Unit, (ByteArray, Long) -> Unit) -> MicrophoneDecoder,
    private val nowNs: () -> Long,
) : AutoCloseable {
    constructor(aacp: AACPManager, outputDirectory: File, onRecoveryRequired: (Long) -> Unit) :
        this(aacp, outputDirectory, onRecoveryRequired, ::EldDecoder, SystemClock::elapsedRealtimeNanos)

    private fun nowMs() = nowNs() / 1_000_000
    private data class ReceivedPacket(
        val units: List<MicrophonePacket.AccessUnit>,
        val receivedNs: Long,
        val packetClock: Long,
    )

    private class Session(val generation: Long, val socket: BluetoothSocket, startedMs: Long, val consumer: LivePcmConsumer?) {
        val packets = ArrayBlockingQueue<ReceivedPacket>(32)
        val stop = AtomicBoolean(false)
        val connected = AtomicBoolean(true)
        val lastPacketMs = AtomicLong(startedMs)
        val receivedPackets = AtomicLong()
        val receivedFrames = AtomicLong()
        val sawAudio = AtomicBoolean(false)
        @Volatile var failure: String? = null
        @Volatile var recovery: Boolean? = null
        @Volatile var quietLiveStop = false
        @Volatile var verifiedQuietStop = false
        @Volatile var stopCompletedMs: Long? = null
        var retainTiming = true // guarded by the microphone owner
        @Volatile var accepting = false
        @Volatile var drainUntilMs = 0L
        @Volatile var worker: Thread? = null
        @Volatile var delivery: BoundedPcmDelivery? = null
    }

    private val mutableState = MutableStateFlow(MicrophoneState())
    val state: StateFlow<MicrophoneState> = mutableState.asStateFlow()
    private val lastTiming = MutableStateFlow<MicrophoneTiming?>(null)
    internal val timing = lastTiming.asStateFlow()
    @Volatile private var session: Session? = null
    private data class QuietStopReceipt(val consumer: LivePcmConsumer, val generation: Long, val socket: BluetoothSocket)
    @Volatile private var quietStopReceipt: QuietStopReceipt? = null
    private var generation = 0L
    @Volatile private var closed = false
    private val packetCallback: (BluetoothSocket, ByteArray, Long) -> Unit = ::receive

    init { aacp.microphonePacketCallback = packetCallback }

    fun start(destination: File? = null): Boolean = start(destination, null)

    /** Accepted starts own and close the consumer; rejected starts leave it with the caller. */
    internal fun startLive(consumer: LivePcmConsumer): Boolean = start(null, consumer)

    @Synchronized
    private fun start(destination: File?, consumer: LivePcmConsumer?): Boolean {
        if (closed || session != null) {
            Log.w("AirPodsMicrophone", "Start rejected: closed=$closed busy=${session != null}")
            return false
        }
        lastTiming.value = null
        val socket = aacp.captureAudioSocket()
        if (socket == null || !socket.isConnected) {
            Log.w("AirPodsMicrophone", "Start rejected: protocol transport disconnected")
            // Call cleanup compares generations to tell whether this attempt ever owned the uplink.
            mutableState.value = MicrophoneState(MicrophonePhase.ERROR, generation, message = "Connect your AirPods first.")
            return false
        }
        val next = Session(++generation, socket, nowMs(), consumer)
        quietStopReceipt = null
        session = next
        mutableState.value = MicrophoneState(MicrophonePhase.STARTING, next.generation)
        Log.i("AirPodsMicrophone", "Session ${next.generation}: capture start accepted, live=${consumer != null}")
        if (consumer != null) next.delivery = BoundedPcmDelivery(consumer,
            { session === next && !next.stop.get() && next.connected.get() && aacp.ownsAudioSocket(socket) },
            { fail(next, it) })
        next.worker = Thread({ capture(next, destination, consumer != null) }, "AirPods microphone").apply { start() }
        return true
    }

    fun stop() {
        session?.let {
            synchronized(it) {
                if (!it.stop.get() && it.consumer == null && it.accepting) it.drainUntilMs = nowMs() + 500
                it.accepting = false
                it.stop.set(true)
            }
            it.delivery?.close()
        }
    }

    internal fun ownsLiveConsumer(consumer: LivePcmConsumer): Boolean = session?.consumer === consumer

    /** One-shot proof of a quiet Stop or a retired session that never attempted Start or received audio. */
    @Synchronized
    internal fun takeQuietLiveStop(consumer: LivePcmConsumer): Boolean {
        val receipt = quietStopReceipt?.takeIf { it.consumer === consumer } ?: return false
        quietStopReceipt = null
        return !closed && session == null && receipt.generation == generation &&
            receipt.socket.isConnected && aacp.ownsAudioSocket(receipt.socket)
    }

    /** The root call route is already quiesced; only its exact quiet uplink can skip native recovery. */
    @Synchronized
    internal fun completeCallStopRecovery(generation: Long, consumer: LivePcmConsumer): Boolean {
        val active = session?.takeIf { it.generation == generation && it.consumer === consumer } ?: return false
        if (!canConfirmQuietLiveStop(active)) return false
        active.recovery = true
        return true
    }

    /** Exclusive decoded-frame boundary, including validated audio still waiting for the decoder. */
    internal fun receivedFrameFloor(consumer: LivePcmConsumer): Long? {
        val active = session ?: return null
        val frames = active.receivedFrames.get()
        return frames.takeIf {
            !closed && session === active && active.consumer === consumer &&
                !active.stop.get() && active.connected.get() && active.failure == null &&
                aacp.ownsAudioSocket(active.socket)
        }
    }

    fun onDisconnected() {
        clearReceipts()?.let {
            it.connected.set(false)
            fail(it, "AirPods disconnected. Reconnect before recording again.")
        }
    }

    fun onPermissionRevoked() {
        clearReceipts()?.let { fail(it, "Microphone access was removed or blocked. Check microphone privacy and Bluetooth access in Settings.") }
    }

    @Synchronized
    private fun clearReceipts(): Session? {
        quietStopReceipt = null
        lastTiming.value = null
        return session?.also { it.retainTiming = false }
    }

    fun completeRecovery(generation: Long, success: Boolean) {
        val active = session?.takeIf { it.generation == generation }
        Log.i("AirPodsMicrophone", "Recovery result: session=$generation accepted=${active != null} success=$success")
        active?.recovery = success
    }

    fun transportFor(generation: Long): BluetoothSocket? = session?.takeIf { it.generation == generation }?.socket

    /** A late packet or changed transport revokes the live-only permission to keep playback running. */
    internal fun canKeepPlayback(generation: Long): Boolean {
        val active = session?.takeIf { it.generation == generation } ?: return false
        return active.quietLiveStop && active.failure == null && canConfirmQuietLiveStop(active)
    }

    private fun canConfirmQuietLiveStop(active: Session): Boolean {
        val stoppedAt = active.stopCompletedMs ?: return false
        return !closed && session === active && active.consumer != null && active.verifiedQuietStop && active.connected.get() &&
            mutableState.value.let { it.generation == active.generation && it.phase == MicrophonePhase.RECOVERING } &&
            aacp.ownsAudioSocket(active.socket) && nowMs() - stoppedAt >= 500 &&
            nowMs() - active.lastPacketMs.get() >= 500
    }

    private fun receive(source: BluetoothSocket, packet: ByteArray, readAtNanos: Long) {
        val active = session ?: run {
            if (quietStopReceipt != null) synchronized(this) {
                if (quietStopReceipt?.socket === source && MicrophonePacket.isAudio(packet)) quietStopReceipt = null
            }
            return
        }
        val acceptingAtReceipt = active.accepting
        if (active.socket !== source || !aacp.ownsAudioSocket(source)) return
        if (!MicrophonePacket.isAudio(packet)) return
        val receivedNs = nowNs()
        active.sawAudio.set(true)
        active.lastPacketMs.set(receivedNs / 1_000_000)
        if (quietStopReceipt != null) synchronized(this) {
            if (quietStopReceipt?.generation == active.generation) quietStopReceipt = null
        }
        if (!acceptingAtReceipt || active.stop.get()) return
        try {
            val units = MicrophonePacket.parse(packet)
            val queued = synchronized(active) {
                if (!active.accepting || active.stop.get()) return
                active.receivedPackets.incrementAndGet()
                // Publish before queueing: a mute boundary must include pending decoder output too.
                val endFrame = active.receivedFrames.addAndGet(units.size.toLong() * AirPodsMicrophoneClock.SAMPLES_PER_UNIT)
                (active.consumer as? CallPcmConsumer)?.packetReceived(readAtNanos, endFrame)
                active.packets.offer(ReceivedPacket(units, receivedNs, MicrophonePacket.packetClock(packet)))
            }
            if (!queued) fail(active, "Microphone decoder could not keep up. Please retry.")
        } catch (_: IllegalArgumentException) {
            fail(active, "AirPods sent an incomplete microphone packet. Please retry.")
        }
    }

    private fun fail(active: Session, message: String) {
        if (session !== active) return
        active.failure = message
        active.accepting = false
        active.stop.set(true)
        active.delivery?.close()
    }

    // Only a normal file Stop can finish already accepted audio. Never drain a live or revoked session.
    private fun canDecode(active: Session): Boolean =
        !closed && active.failure == null && active.connected.get() &&
            (!active.stop.get() || (active.consumer == null && nowMs() < active.drainUntilMs))

    private fun finishRecording(active: Session, decoder: MicrophoneDecoder, timing: MicrophoneTimingRecorder) {
        if (active.drainUntilMs == 0L || active.receivedFrames.get() == 0L) return
        val cancelled = { !canDecode(active) || !aacp.ownsAudioSocket(active.socket) }
        try {
            while (!cancelled()) {
                val packet = active.packets.poll() ?: break
                timing.record(packet.units, packet.packetClock, packet.receivedNs, nowNs())
                packet.units.forEach { decoder.decode(it.bytes, cancelled) }
            }
            if (!cancelled()) decoder.finish(cancelled)
            val expected = active.receivedFrames.get()
            check(!cancelled() && decoder.decodedFrames == expected && mutableState.value.decodedFrames == expected)
        } catch (_: Exception) {
            if (active.failure == null) active.failure = "Recording incomplete. The last microphone audio could not be saved."
        }
    }

    private fun capture(active: Session, destination: File?, live: Boolean) {
        val startedNs = nowNs()
        val started = startedNs / 1_000_000
        val clock = MicrophoneClockStats(startedNs)
        val timing = MicrophoneTimingRecorder()
        var lastPcm = started
        var bytesDecoded = 0L
        var writer: PcmWaveWriter? = null
        var decoder: MicrophoneDecoder? = null
        var attemptedStart = false
        var outputFormat: PcmFormat? = null
        var outputFile: File? = null
        var captureEnded = started
        try {
            val currentDecoder = decoderFactory(format@{ format ->
                if (!canDecode(active)) return@format
                check(format == BoundedPcmDelivery.FORMAT) { "Unexpected microphone PCM format" }
                if (outputFormat == null) {
                    outputFormat = format
                    Log.i("AirPodsMicrophone", "Session ${active.generation}: PCM16 format ${format.sampleRate} Hz, ${format.channels} channel")
                    if (!live) {
                        check(outputDirectory.exists() || outputDirectory.mkdirs()) { "Cannot create recording directory" }
                        outputFile = destination ?: File.createTempFile("airpods-mic-", ".wav", outputDirectory)
                        if (destination == null) pruneMicrophoneRecordings(outputDirectory, checkNotNull(outputFile))
                        writer = PcmWaveWriter(checkNotNull(outputFile), format)
                    }
                }
            }, pcm@{ bytes, timestamp ->
                if (!canDecode(active)) return@pcm
                check(aacp.ownsAudioSocket(active.socket)) { "Microphone connection changed" }
                if (live && active.delivery?.offer(bytes, timestamp) != true) return@pcm
                writer?.write(bytes)
                if (bytesDecoded == 0L) Log.i("AirPodsMicrophone", "Session ${active.generation}: first decoded PCM")
                bytesDecoded += bytes.size
                lastPcm = nowMs()
                val format = checkNotNull(outputFormat)
                val phase = if (active.stop.get()) MicrophonePhase.STOPPING else MicrophonePhase.CAPTURING
                mutableState.value = MicrophoneState(phase, active.generation,
                    format = format, file = outputFile, pcmDurationMs = format.durationMs(bytesDecoded),
                    wallDurationMs = lastPcm - started, level = calculateLevel(bytes),
                    receivedPackets = active.receivedPackets.get(), decodedFrames = bytesDecoded / format.frameSize)
            })
            decoder = currentDecoder
            check(active.connected.get() && !active.stop.get()) { "Microphone start cancelled" }
            check(aacp.requestMicrophoneStream(active.socket) {
                // After transport admission, immediately before the write, including a synchronous reply.
                synchronized(active) {
                    check(!closed && !active.stop.get() && active.connected.get())
                    attemptedStart = true
                    active.accepting = true
                }
            }) { "Could not start the AirPods microphone" }
            Log.i("AirPodsMicrophone", "Session ${active.generation}: microphone Start sent")
            val deadline = nowMs() + 5_000
            while (!active.stop.get()) {
                check(aacp.ownsAudioSocket(active.socket)) { "Microphone connection changed" }
                val packet = active.packets.poll(10, TimeUnit.MILLISECONDS)
                if (packet != null) timing.record(packet.units, packet.packetClock, packet.receivedNs, nowNs())
                packet?.units?.forEach { unit ->
                    if (canDecode(active)) currentDecoder.decode(unit.bytes) { !canDecode(active) }
                }
                if (canDecode(active)) currentDecoder.drain()
                if (active.stop.get()) break
                if (packet != null) {
                    clock.packet(packet.units.map { it.timestamp }, packet.receivedNs, currentDecoder.decodedFrames)
                }
                val now = nowMs()
                check(if (bytesDecoded == 0L) now < deadline else now - lastPcm < 5_000) {
                    "No decoded microphone audio. Please retry."
                }
                check(bytesDecoded == 0L || now - active.lastPacketMs.get() < 2_000) {
                    "Microphone stream was interrupted. Please retry."
                }
                if (!live && now - started >= 60_000) stop()
            }
        } catch (e: Exception) {
            Log.w("AirPodsMicrophone", "Session ${active.generation}: capture ended (${e.javaClass.simpleName})")
            if (active.failure == null && (!active.stop.get() || active.drainUntilMs != 0L))
                active.failure = e.message ?: "Microphone capture failed"
        } finally {
            captureEnded = nowMs()
            if (Log.isLoggable("AirPodsMicrophone", Log.DEBUG)) clock.snapshot()?.let { stats ->
                Log.d("AirPodsMicrophone", "Session ${active.generation}: clock first_packet_ms=${stats.firstPacketMs} warmup_ms=${stats.warmupMs} steady_ms=${stats.steadyMs} aus=${stats.accessUnits} decoded_frames=${stats.decodedFrames} decoded_output_hz=${stats.decodedOutputHz} presentation_hz=${AirPodsMicrophoneClock.DECODED_PCM_RATE} timestamp_ticks=${stats.timestampTicks} intervals=${stats.timestampIntervals} repeats=${stats.repeats} backwards=${stats.backwards}")
            }
            active.accepting = false
            active.stop.set(true)
            active.delivery?.close()
            val stopUplink = attemptedStart && active.connected.get()
            if (stopUplink) {
                mutableState.value = mutableState.value.copy(phase = MicrophonePhase.STOPPING)
                sendStop(active)
            }
            if (decoder != null && !live && active.failure == null) finishRecording(active, decoder, timing)
            active.packets.clear()
            try { decoder?.close() } catch (_: Exception) { active.failure = "Microphone decoder did not close cleanly" }
            try { writer?.close() } catch (_: Exception) { active.failure = "Could not finish the microphone recording" }
            if (stopUplink && active.connected.get()) {
                try { finishUplink(active) } catch (_: Exception) {
                    active.failure = "Microphone cleanup failed. Reconnect your AirPods."
                }
            }
            finishSession(active, timing, attemptedStart, captureEnded - started)
            if (closed && aacp.microphonePacketCallback === packetCallback) aacp.microphonePacketCallback = null
        }
    }

    private fun finishSession(active: Session, timing: MicrophoneTimingRecorder, attemptedStart: Boolean, elapsedMs: Long) {
        val savedTiming: MicrophoneTiming?
        val terminal = synchronized(this) {
            if (session !== active) return
            val current = !closed && active.connected.get() && aacp.ownsAudioSocket(active.socket)
            val neverStarted = !attemptedStart && !active.sawAudio.get() && current
            quietStopReceipt = active.consumer?.takeIf { neverStarted || canConfirmQuietLiveStop(active) }
                ?.let { QuietStopReceipt(it, active.generation, active.socket) }
            savedTiming = if (active.retainTiming && current) timing.snapshot() else null
            lastTiming.value = savedTiming
            val result = terminalState(active, elapsedMs)
            // A terminal-state collector may immediately take the receipt and start a new session.
            session = null
            mutableState.value = result
            result
        }
        val tag = "AirPodsMicrophone"
        Log.i(tag, "Session ${active.generation}: ${terminal.phase}, PCM ${terminal.pcmDurationMs} ms, elapsed ${terminal.wallDurationMs} ms, error=${active.failure != null}, reason=${active.failure.orEmpty()}")
        if (savedTiming != null && Log.isLoggable(tag, Log.DEBUG)) {
            Log.d(tag, "Session ${active.generation}: bundle timing $savedTiming")
        }
    }

    private fun terminalState(active: Session, elapsedMs: Long): MicrophoneState {
        val failure = active.failure
        return mutableState.value.copy(
            phase = if (failure == null) MicrophonePhase.IDLE else MicrophonePhase.ERROR,
            message = failure ?: if (active.consumer != null) "Microphone stopped." else
                "Recording stopped. Confirm playback in both AirPods, then check the recording duration and pitch.",
            wallDurationMs = elapsedMs,
            level = 0f,
        )
    }

    private fun sendStop(active: Session) {
        active.stopCompletedMs = null
        if (runCatching { aacp.endMicrophoneStream(active.socket) }.getOrDefault(false))
            active.stopCompletedMs = nowMs()
        else active.failure = "Could not stop the AirPods microphone. Reconnect your AirPods."
    }

    private fun awaitQuietUplink(active: Session): Boolean {
        repeat(2) { attempt ->
            if (!active.connected.get()) return false
            if (attempt > 0) sendStop(active)
            val stoppedAt = active.stopCompletedMs ?: return@repeat
            val deadline = stoppedAt + 2_000
            while (active.connected.get() && nowMs() < deadline) {
                if (nowMs() - active.lastPacketMs.get() >= 500 &&
                    nowMs() - stoppedAt >= 500) {
                    return true
                }
                Thread.sleep(25)
            }
        }
        return false
    }

    private fun finishUplink(active: Session) {
        val firstStopSucceeded = active.stopCompletedMs != null
        val quiet = awaitQuietUplink(active)
        if (!active.connected.get()) return
        if (!quiet) active.failure = "Microphone uplink did not stop. Reconnect your AirPods."
        // Disposal still owes the buds a verified Stop, but the controller has retired
        // its playback bridge. It cannot answer a new or outstanding recovery request.
        if (closed) return
        active.verifiedQuietStop = quiet && firstStopSucceeded
        active.quietLiveStop = active.consumer != null && quiet && active.failure == null
        mutableState.value = mutableState.value.copy(phase = MicrophonePhase.RECOVERING)
        Log.i("AirPodsMicrophone", "Session ${active.generation}: recovering playback, quiet=$quiet")
        awaitPlaybackRecovery(active)
    }

    private fun awaitPlaybackRecovery(active: Session) {
        try {
            if (closed) return // A synchronous state collector can close on RECOVERING.
            onRecoveryRequired(active.generation)
            val deadline = nowMs() + 8_000
            while (!closed && active.connected.get() && active.recovery == null) {
                if (nowMs() >= deadline) break
                Thread.sleep(25)
            }
            if (!closed && active.connected.get() && active.recovery != true)
                active.failure = "Playback recovery could not be confirmed. Reconnect your AirPods."
        } catch (_: Exception) {
            active.failure = "Playback recovery failed. Reconnect your AirPods."
        }
    }

    override fun close() {
        synchronized(this) {
            closed = true
            clearReceipts()
            stop()
            if (session == null && aacp.microphonePacketCallback === packetCallback) aacp.microphonePacketCallback = null
        }
    }
}
