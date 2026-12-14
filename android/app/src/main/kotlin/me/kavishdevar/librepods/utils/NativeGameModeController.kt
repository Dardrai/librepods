/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.utils

import android.bluetooth.BluetoothSocket
import android.os.Build
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import me.kavishdevar.librepods.BuildConfig
import me.kavishdevar.librepods.core.bluetooth.aacp.ListeningSession
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.bluetooth.aacp.types.AudioSourceType
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.ConnectionState
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Coordinates the current audio route only. It never connects a device or selects a codec. */
class NativeGameModeController(
    private val device: AppleDevice,
    parentScope: CoroutineScope,
    private val restartPlayback: suspend (() -> Boolean, suspend () -> Unit) -> Boolean = { _, _ -> false },
    private val hostBlocked: () -> Boolean,
) : AutoCloseable {
    enum class Issue { NONE, UNSUPPORTED, WAITING_FOR_AUDIO, WAITING_FOR_TIMING, BUSY, REQUEST_FAILED,
        REPORT_UNCONFIRMED, CLOCK_UNCONFIRMED, RESTORE_UNCONFIRMED, OWNER_LOST, RETARGET_UNCONFIRMED }
    enum class AudioRecoveryResult { RESTARTED, NOT_AVAILABLE, UNCONFIRMED }
    data class State(val desiredOn: Boolean = false, val available: Boolean = false,
        val active: Boolean = false, val restoring: Boolean = false,
        val remoteRestorePending: Boolean = false, val issue: Issue = Issue.NONE,
        val hostSupported: Boolean = false, val receiverTargetMs: Int = 0, val receiverReportTenths: Int = 0,
        val receiverReportSerial: Long = 0, val receiverReportAtMs: Long = 0, val shortMotionPublished: Boolean = false,
        val adaptiveBufferAvailable: Boolean = false, val requestedReceiverTargetMs: Int = 0,
        val receiverTargetFeedbackPending: Boolean = false)

    private val mutableState = MutableStateFlow(State())
    val state = mutableState.asStateFlow()
    private data class Request(val enabled: Boolean = false, val targetMs: Int = BuildConfig.GAME_RECEIVER_TARGET_MS,
        val adaptiveBuffer: Boolean = false) {
        fun allowsTarget(target: Int) = target == targetMs ||
            (adaptiveBuffer && target in targetMs..NativeGameModePolicy.TARGET_RANGE_MS.last)
    }

    private val request = MutableStateFlow(Request())
    private val closed = AtomicBoolean()
    private val microphoneBlocked = AtomicBoolean()
    // Changing the selected target cancels a buffer write, but should not strand a paused player.
    private val audioInterruptions = AtomicLong()
    private val cancellationEpoch = AtomicLong()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val engineMutex = Mutex()
    private val effectMutex = Mutex()
    private val recoveryMutex = Mutex()
    private val wakeup = Channel<Unit>(Channel.CONFLATED)
    private val restoreStore by lazy { NativeGameRestoreStore(device.context.applicationContext) }
    private val ports = AndroidPorts()
    private val keepFlushBaseline = BuildConfig.PRIVATE_GAME_KEEP_FLUSH_BASELINE
    private val engine = NativeGameModeEngine(ports, keepFlushBaseline, BuildConfig.GAME_RECEIVER_TARGET_MS)
    private val runner = scope.launch {
        while (isActive) {
            try {
                val next = engineMutex.withLock {
                    val wanted = request.value
                    val eligible = eligible()
                    val checkHost = eligible || wanted.enabled || engine.holdSerial > 0 || engine.remoteRestorePending
                    val blocked = checkHost && blocked()
                    ports.senderAllowed = eligible && !blocked
                    engine.tick(wanted.enabled, eligible, blocked, captureControl(),
                        wanted.targetMs, wanted.adaptiveBuffer)
                }
                mutableState.update {
                    val wanted = request.value
                    next.copy(desiredOn = wanted.enabled, active = next.active && wanted.enabled &&
                        !blocked() && !closed.get(), adaptiveBufferAvailable = next.adaptiveBufferAvailable &&
                        !BuildConfig.GAME_RECEIVER_TARGET_LOCKED)
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                mutableState.update { it.copy(active = false, issue = Issue.REQUEST_FAILED,
                    remoteRestorePending = engine.remoteRestorePending) }
            }
            val interval = if (request.value.enabled || engine.holdSerial > 0 || engine.remoteRestorePending) 100L else 1000L
            if (withTimeoutOrNull(interval) { wakeup.receiveCatching().isClosed } == true) break
        }
    }
    private val parentCompletion = parentScope.coroutineContext[Job]?.invokeOnCompletion { close() }

    fun setDesiredOn(enabled: Boolean, targetMs: Int? = null, adaptiveBuffer: Boolean = false) {
        if (closed.get()) return
        val target = NativeGameModePolicy.configuredTargetMs(targetMs)
        val wanted = Request(enabled, target, adaptiveBuffer && !BuildConfig.GAME_RECEIVER_TARGET_LOCKED)
        if (request.value != wanted) cancellationEpoch.incrementAndGet()
        request.value = wanted
        mutableState.update { it.copy(desiredOn = enabled, active = it.active && enabled) }
        wakeup.trySend(Unit)
    }

    /** A user-requested restart uses normal media controls and leaves Game Mode selection alone. */
    suspend fun recoverAudio(): AudioRecoveryResult = scope.async { recoverOwnedAudio() }.await()

    private suspend fun recoverOwnedAudio(): AudioRecoveryResult {
        if (!recoveryMutex.tryLock()) return AudioRecoveryResult.NOT_AVAILABLE
        return try {
            recoverCurrentAudio()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            AudioRecoveryResult.UNCONFIRMED
        } finally {
            recoveryMutex.unlock()
        }
    }

    private fun controlRouteReady() = !closed.get() && !blocked() && eligible()

    private suspend fun recoverCurrentAudio(): AudioRecoveryResult {
        val interruption = audioInterruptions.get()
        val ownership = device.state.value.stemOwnerGeneration
        val owner = captureControl() ?: return AudioRecoveryResult.NOT_AVAILABLE
        if (!controlRouteReady() || !engineMutex.withLock { engine.canRequestRestart(owner) })
            return AudioRecoveryResult.NOT_AVAILABLE
        val peer = owner.peer.map(Int::toByte).toByteArray()
        val client = NativeGameTransportClient.get(device.context)
        return restartVerifiedAudio(peer, SystemClock.elapsedRealtime(), client::query, client::ownsServer,
            restartPlayback, preflight = { sample, server ->
                engineMutex.withLock { engine.canRequestRestart(owner, sample.receipt(server)) }
            }) {
            val state = device.state.value
            state.localControlPermitted && state.stemOwnerGeneration == ownership &&
                controlRouteReady() && ports.owns(owner) && audioInterruptions.get() == interruption
        }
    }

    // A microphone or handover may begin and end between two polls, even on the same media channel.
    private fun blockAudioControl() {
        microphoneBlocked.set(true)
        audioInterruptions.incrementAndGet()
        cancellationEpoch.incrementAndGet()
        val archive = device.audioDiagnostics
        synchronized(ports) {
            archive.listening.value?.let { archive.observeSender(it.id, null) }
        }
    }

    /** Only local clock normalization gates microphone admission; remote readback never delays calls. */
    suspend fun suspendForMicrophone(): Boolean {
        blockAudioControl()
        mutableState.update { it.copy(active = false) }
        val hold = engine.hold ?: return true
        if (!engine.nativeObligation) return true
        val normal = try {
            withTimeoutOrNull(500) {
                effectMutex.withLock {
                    var snapshot = ports.cancelClockUnchecked(hold)
                    while (snapshot != null && (snapshot.clockPending || snapshot.clockInterval != 10)) {
                        delay(20)
                        snapshot = ports.pollUnchecked(hold)
                    }
                    snapshot != null && !snapshot.clockPending && snapshot.clockInterval == 10
                }
            } == true
        } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { false }
        scope.launch { restoreOwned() }
        return normal
    }

    fun resumeAfterMicrophone() { microphoneBlocked.set(false); wakeup.trySend(Unit) }

    /** A profile release needs both local and remote cleanup confirmed before closing AACP. */
    suspend fun suspendForHandover(): Boolean {
        if (closed.get()) return false
        blockAudioControl()
        return try {
            withTimeoutOrNull(3000) {
                engineMutex.withLock { engine.shutdown(captureControl()) }
                var quiet = false
                while (!quiet) {
                    quiet = engineMutex.withLock {
                        val next = engine.tick(false, eligible(), true, captureControl())
                        mutableState.value = next.copy(desiredOn = request.value.enabled, active = false)
                        engine.holdSerial == 0L && !engine.remoteRestorePending
                    }
                    if (!quiet) delay(20)
                }
                true
            } == true
        } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { false }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        request.update { it.copy(enabled = false) }
        blockAudioControl()
        mutableState.update { it.copy(desiredOn = false, active = false,
            restoring = engine.holdSerial > 0 || engine.remoteRestorePending) }
        runner.cancel()
        parentCompletion?.dispose()
        // This scope deliberately outlives a cancelled service scope long enough for owned cleanup.
        scope.launch {
            try {
                withContext(NonCancellable) {
                    withTimeoutOrNull(3000) { restoreOwned() }
                }
            } finally {
                scope.cancel()
                wakeup.close()
            }
        }
    }

    private suspend fun restoreOwned() {
        try { engineMutex.withLock { engine.shutdown(captureControl()) } }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {
            mutableState.update { it.copy(active = false, restoring = false,
                remoteRestorePending = engine.remoteRestorePending, issue = Issue.RESTORE_UNCONFIRMED) }
        }
    }

    private fun eligible() = Build.VERSION.SDK_INT == 37 && NativeGameModePolicy.supportsReceiver(device.metadata.value)
    private fun blocked() = microphoneBlocked.get() || runCatching(hostBlocked).getOrDefault(true)
    private fun captureControl(): GameControlOwner? {
        if (device.connectionState.value != ConnectionState.CONNECTED) return null
        val state = device.state.value
        if (state.remoteMediaActive || state.audioSource.type == AudioSourceType.CALL) return null
        val session = state.controlSession
        val socket = device.aacp.captureAudioSocket() ?: return null
        if (session <= 0 || device.state.value.controlSession != session || !device.aacp.ownsAudioSocket(socket)) return null
        val peer = device.macAddress.value.split(':').map { it.toIntOrNull(16) ?: return null }
        if (peer.size != 6 || peer.any { it !in 0..255 } || peer.all { it == 0 } || peer.all { it == 255 }) return null
        return GameControlOwner(peer, session, socket, state.remoteMediaGeneration)
    }

    private inner class AndroidPorts : NativeGameModePorts {
        private fun client() = NativeGameTransportClient.get(device.context)
        override fun nowMs() = SystemClock.elapsedRealtime()
        override fun owns(owner: GameControlOwner): Boolean {
            val current = captureControl() ?: return false
            return current.session == owner.session && current.peer == owner.peer && current.socket === owner.socket &&
                current.remoteMediaGeneration == owner.remoteMediaGeneration
        }
        private fun bytes(owner: GameControlOwner) = owner.peer.map(Int::toByte).toByteArray()
        private fun decode(reply: NativeGameTransportClient.Reply): GameNativeReceipt? =
            if (!reply.successful) null else NativeGameSnapshot.parse(reply.values)?.receipt(reply.server)
        override suspend fun receiverRestoreRecord(peer: List<Int>) = withContext(Dispatchers.IO) {
            runCatching { restoreStore.load(peer) }.getOrNull()
        }
        override suspend fun rememberReceiverWrite(record: NativeGameRestoreRecord,
            replacing: NativeGameRestoreRecord?) = withContext(Dispatchers.IO) {
            runCatching { restoreStore.remember(record, replacing) }.getOrDefault(false)
        }
        override suspend fun forgetReceiverWrite(record: NativeGameRestoreRecord) {
            withContext(Dispatchers.IO) { runCatching { restoreStore.forget(record) } }
        }
        // Guarded by engineMutex. Reuse the host check and the ordinary query or heartbeat.
        var senderAllowed = false
        private fun listeningOwner(session: ListeningSession): GameControlOwner? {
            val state = device.state.value
            val primary = state.budRoleRaw.takeIf { it.size == 4 }?.firstOrNull()
            if (!senderAllowed || closed.get() || microphoneBlocked.get()) return null
            if (!state.localControlPermitted || primary != session.primary) return null
            return captureControl()
        }
        override suspend fun snapshot(heartbeat: GameNativeHold?): GameNativeReceipt? {
            val transport = client()
            val archive = device.audioDiagnostics
            val session = archive.listening.value?.takeIf { it.stoppedAtMillis == null }
                ?: return readSnapshot(transport, heartbeat)
            val epoch = cancellationEpoch.get()
            val before = listeningOwner(session)
            val receipt = readSnapshot(transport, heartbeat)
            if (archive.listening.value === session) {
                val current = receipt?.takeIf { transport.ownsServer(it.server) }
                val sample = current?.listeningSample(session, before, listeningOwner(session), nowMs())
                // Serialize only publication with invalidation. Never hold this lock across transport I/O.
                synchronized(this) {
                    archive.observeSender(session.id, sample?.takeIf { epoch == cancellationEpoch.get() })
                }
            }
            return receipt
        }
        private suspend fun readSnapshot(transport: NativeGameTransportClient, heartbeat: GameNativeHold?): GameNativeReceipt? {
            if (heartbeat != null)
                decode(transport.heartbeat(heartbeat.serial, heartbeat.server))?.let { return it }
            return decode(transport.query())
        }
        override suspend fun prepare(owner: GameControlOwner, route: GameNativeReceipt,
            recovering: NativeGameRestoreRecord?) = effectMutex.withLock {
            if (recovering != null && (recovering.peer != owner.peer || !recovering.canRestoreReceiver(route)))
                return@withLock null
            val clear = withContext(Dispatchers.IO) {
                runCatching { restoreStore.load(owner.peer) == recovering }.getOrDefault(false)
            }
            if (!clear || !request.value.enabled) return@withLock null
            if (!controlRouteReady() || !owns(owner)) null
            else decode(client().prepare(bytes(owner), route.host.mediaGeneration, route.encoderGeneration,
                route.acl, route.server))
        }
        override suspend fun target(owner: GameControlOwner, route: GameNativeReceipt,
            serial: Long, targetMs: Int, prefill: Boolean): GameTargetWrite = effectMutex.withLock {
            fun rejected(reason: String): GameTargetWrite {
                if (BuildConfig.DEBUG && Log.isLoggable("LibrePodsGameMode", Log.DEBUG))
                    Log.d("LibrePodsGameMode", "target=$targetMs rejected=$reason attempted=false")
                return GameTargetWrite(false, nowMs(), mayHaveReachedRemote = false)
            }
            if (!request.value.allowsTarget(targetMs) && targetMs != NativeGameModePolicy.RESTORE_TARGET_MS)
                return@withLock rejected("invalid-target")
            if (!owns(owner)) return@withLock rejected("owner-changed")
            val epoch = cancellationEpoch.get()
            val preflightStart = nowMs()
            var proof: GameNativeReceipt? = null
            var attempts = 0
            while (proof == null && attempts++ < 4) {
                client().query() // Request a current native-main observation, not a cached route.
                delay(20)
                val sample = decode(client().poll(serial, route.server))
                if (sample != null && sample.observedMs >= preflightStart) proof = sample
            }
            val current = proof ?: return@withLock rejected("no-current-native-proof")
            if (targetMs != NativeGameModePolicy.RESTORE_TARGET_MS && !route.sameReceiverRoute(current))
                return@withLock rejected("media-stream-changed")
            val checkedAt = nowMs()
            if (!NativeGameTargetGuard.preflight(owner, route, serial, current, targetMs, checkedAt,
                    keepFlushBaseline, targetMs, prefill)) {
                if (BuildConfig.DEBUG && Log.isLoggable("LibrePodsGameMode", Log.DEBUG)) {
                    val sameRequest = serial > 0 && current.serial == serial && current.requestPeer == owner.peer &&
                        current.requestMedia == route.host.mediaGeneration && current.requestEncoder == route.encoderGeneration &&
                        current.requestAcl == route.acl
                    val sameHost = current.host.peer == owner.peer && current.host.mediaGeneration == route.host.mediaGeneration
                    val sameEncoderAcl = current.encoderGeneration == route.encoderGeneration && current.acl == route.acl
                    Log.d("LibrePodsGameMode", "target=$targetMs preflight observedAgeMs=${checkedAt - current.observedMs} " +
                        "sameReqTuple=$sameRequest hostSamePeerMedia=$sameHost sameEncoderAcl=$sameEncoderAcl " +
                        "holding=${current.holding} busy=${current.busy} " +
                        "currentKnown=${current.currentKnown} current=${current.current} " +
                        "baselineKnown=${current.baselineKnown} baseline=${current.baseline} " +
                        "streaming=${current.host.streaming} encoderReady=${current.host.encoderReady} " +
                        "scoOrMicrophone=${current.host.scoOrMicrophone} " +
                        "clockAvailable=${current.host.clockReady} leaseRemainingMs=${current.leaseDeadlineMs - checkedAt} " +
                        "desired=${request.value.enabled} blocked=${blocked()}")
                }
                return@withLock rejected("native-preflight")
            }
            val provenAt = current.observedMs
            val write = writeReceiverTarget(owner, targetMs, current) {
                // A cross-process route proof cannot make this app-owned socket write atomic.
                val wanted = request.value
                NativeGameTargetGuard.finalWrite(owns(owner) && client().ownsServer(route.server), targetMs, nowMs(), provenAt,
                    epoch, cancellationEpoch.get(), !closed.get() && wanted.enabled &&
                        (prefill || wanted.allowsTarget(targetMs)) && !blocked() && eligible(),
                    current.leaseDeadlineMs, targetMs, prefill)
            }
            if (!write.sent && BuildConfig.DEBUG && Log.isLoggable("LibrePodsGameMode", Log.DEBUG)) {
                val reason = if (write.mayHaveReachedRemote) "transport-or-publication" else "final-write-fence"
                Log.d("LibrePodsGameMode", "target=$targetMs rejected=$reason attempted=${write.mayHaveReachedRemote}")
            }
            write
        }

        override suspend fun restoreReplacedReceiver(owner: GameControlOwner,
            record: NativeGameRestoreRecord, route: GameNativeReceipt): GameTargetWrite = effectMutex.withLock {
            val saved = receiverRestoreRecord(owner.peer)
            fun stillOwned() = owner.peer == record.peer && controlRouteReady() && owns(owner)
            if (saved != record || !stillOwned())
                return@withLock GameTargetWrite(false, nowMs(), mayHaveReachedRemote = false)
            val epoch = cancellationEpoch.get()
            val started = nowMs()
            // QUERY proves the current route without renewing an old native lease.
            repeat(4) {
                val value = decode(client().query())
                val verifiedAt = nowMs()
                val fresh = value != null && value.observedMs >= started && verifiedAt - value.observedMs in 0..100
                if (value != null && fresh && matchesRestoreRoute(route, record, value)) {
                    return@withLock writeReceiverTarget(owner, NativeGameModePolicy.RESTORE_TARGET_MS, value) {
                        stillOwned() && client().ownsServer(value.server) && epoch == cancellationEpoch.get() &&
                            nowMs() - value.observedMs in 0..100
                    }
                }
                delay(20)
            }
            GameTargetWrite(false, nowMs(), mayHaveReachedRemote = false)
        }

        private fun matchesRestoreRoute(route: GameNativeReceipt, record: NativeGameRestoreRecord,
            value: GameNativeReceipt): Boolean = route.sameReceiverRoute(value) && record.canRestoreReceiver(value)

        private suspend fun writeReceiverTarget(owner: GameControlOwner, targetMs: Int, preflight: GameNativeReceipt,
            isValid: () -> Boolean): GameTargetWrite {
            var boundaryNs = SystemClock.elapsedRealtimeNanos()
            var attempted = false
            val sent = withContext(Dispatchers.IO) {
                device.aacp.sendControlCommand(ControlCommandIdentifier.JITTER_BUFFER.value,
                    byteArrayOf(targetMs.toByte(), 0, 0, 0), expectedSocket = owner.socket as BluetoothSocket,
                    beforeWrite = {
                        boundaryNs = SystemClock.elapsedRealtimeNanos()
                        attempted = true
                    },
                    isValid = isValid)
            }
            return GameTargetWrite(sent, boundaryNs / 1_000_000, boundaryNs, attempted, preflight)
        }
        override suspend fun beginClock(serial: Long, owner: GameControlOwner, route: GameNativeReceipt,
            clock: NativeGameModePolicy.Clock, restoring: Boolean) = effectMutex.withLock {
            if (closed.get() || blocked()) return@withLock null
            if ((!restoring && !request.value.enabled) || !owns(owner)) null
            else decode(client().beginClock(serial, bytes(owner), route.host.mediaGeneration,
                route.encoderGeneration, route.acl, clock.intervalTenths, clock.driftMs, route.server))
        }
        suspend fun cancelClockUnchecked(hold: GameNativeHold) =
            decode(client().cancelClock(hold.serial, hold.server))
        suspend fun pollUnchecked(hold: GameNativeHold) = decode(client().poll(hold.serial, hold.server))
        override suspend fun cancelClock(hold: GameNativeHold) = effectMutex.withLock { cancelClockUnchecked(hold) }
        override suspend fun restore(hold: GameNativeHold) =
            effectMutex.withLock { decode(client().restore(hold.serial, hold.server)) }
    }
}

private fun NativeGameSnapshot.receipt(server: String?): GameNativeReceipt {
    val address = peer.map { it.toInt() and 255 }
    return GameNativeReceipt(host = NativeGameModePolicy.Host(address, mediaGeneration, startedMs,
        delaySerial, delayReceivedMs, delayTenths, hostFlags and 8 != 0, hostFlags and 4 != 0,
        supported, clockAvailable, streaming, hostFlags and 32 != 0, delayReceivedNs), supported = supported, busy = busy,
        phase = phase, serial = serial, submittedSerial = submittedSerial, holding = holding,
        baselineKnown = baselineKnown, baseline = baselineSlots, currentKnown = currentKnown,
        current = currentSlots, restorePending = restorePending, encoderGeneration = encoderGeneration,
        acl = aclHandle, requestPeer = requestPeer.map { it.toInt() and 255 }, requestMedia = requestMediaGeneration,
        requestEncoder = requestEncoderGeneration, requestAcl = requestAclHandle,
        clockRequest = clockRequestSerial, clockPending = clockPending, clockPhase = clockPhase,
        clockSerial = clockSerial, clockEncoder = clockEncoderGeneration,
        clockPeer = clockPeer.map { it.toInt() and 255 }, clockInterval = clockInterval,
        observedMs = observedMs, leaseDeadlineMs = leaseDeadlineMs, noControllerMutation = noControllerMutation,
        server = server, lease = leaseOwner, operation = operation, routeValid = routeValid,
        mediaCid = mediaCid, startedNs = startedNs, clockSettled = clockSettled,
        keepFlushBaseline = keepFlushBaseline, shortMotionPublished = shortMotionPublished,
        senderGapEndUs = senderGapEndUs, senderGapUs = senderGapUs, expiredSourceUnits = expiredSourceUnits)
}
