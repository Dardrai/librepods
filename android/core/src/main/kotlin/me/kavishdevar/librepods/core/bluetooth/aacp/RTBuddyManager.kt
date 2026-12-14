package me.kavishdevar.librepods.core.bluetooth.aacp

import com.google.protobuf.ByteString
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.AACPPacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.RTBuddyPacket
import me.kavishdevar.librepods.core.bluetooth.aacp.rtbuddy.proto.RequestAllDescriptors
import me.kavishdevar.librepods.core.bluetooth.aacp.rtbuddy.proto.SensorDataWX
import me.kavishdevar.librepods.core.bluetooth.aacp.rtbuddy.proto.SensorServiceSetting
import me.kavishdevar.librepods.core.bluetooth.aacp.rtbuddy.proto.SensorServiceType
import me.kavishdevar.librepods.core.bluetooth.aacp.types.SensorDataWxBuddyPayload
import me.kavishdevar.librepods.core.bluetooth.aacp.types.RemoteHidBuddyPayload
import me.kavishdevar.librepods.core.data.apple.BuddyState
import me.kavishdevar.librepods.core.data.apple.MotionReport
import me.kavishdevar.librepods.core.devices.PacketDestination
import java.util.function.LongSupplier
import kotlin.time.Duration
import kotlin.time.Duration.Companion.microseconds

/** One typed sensor session; every write belongs to the socket captured by its callbacks. */
internal class RTBuddyManager(
    private val sendPacket: (AACPPacket) -> Boolean,
    private val sendRaw: (ByteArray) -> Boolean,
    private val isCurrent: () -> Boolean,
    private val firmwareMajor: () -> Int?,
    private val onMotion: (motion: SensorReports.Motion, receivedAtNanos: Long) -> Unit,
    private val onHeartRate: (SensorReports.HeartRate) -> Unit,
    private val onMotionState: (BuddyState) -> Unit,
    private val onHeartRateState: (BuddyState) -> Unit,
    private val remoteAllowed: () -> Boolean = { false },
    private var motionIntervalUs: Int? = null,
    private val sharedMotionOwners: MotionOwners? = null,
    private val sourceTiming: MotionSourceTiming? = null,
    private val onReadFinished: (Boolean) -> Unit = {},
    private val sourceClockNanos: LongSupplier = LongSupplier(System::nanoTime),
    private val directedMotionAllowed: () -> Boolean = { false },
    private val stemAllowed: () -> Boolean = { false },
    private val stemProbeAllowed: () -> Boolean = { true },
    private val stemIdle: () -> Boolean = { false },
    private val onStemRefresh: (Boolean) -> Unit = {},
    private val onDescriptors: (Int, Int, Int) -> Unit = { _, _, _ -> },
    private val stemWrite: (ByteArray, () -> Boolean) -> Boolean = { _, _ -> false },
    private val meterPlaybackAllowed: () -> Boolean = { false },
) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val frames = SensorFrames()
    private val reports = SensorReports()
    private var sequence = 0
    private var descriptorsRequested = false
    private val legacyMotionOwner = Any()
    private val motionOwners = sharedMotionOwners ?: MotionOwners()
    private var motionWanted = false
    private var heartWanted = false
    private var suspended = false
    private var closed = false
    private var motionLive: Int? = null
    private var motionAppliedIntervalUs: Int? = null
    private var motionNative = false
    private var motionRemote = false
    private var directedMotion = false
    private var directedMotionRejected = false
    private var awaitingDirectedCapability = false
    private var motionFifoAck: Job? = null
    private var motionStopping = false
    private var stopRetry = false
    private var remoteService: Int? = null
    private var remoteRequested = false
    private var motionSince = 0L
    private var lastMotion = 0L
    private var lastHeartNanos = 0L
    private var heartJob: Job? = null
    private var heartEpoch = 0L
    private val route = StemRoute(::now, ::stopStemProbe)
    private val stems = route.stems
    private val primary get() = route.primary
    private val catalogPrimary get() = route.catalogPrimary
    val primaryGeneration get() = primary.generation
    val stemProbe = StemProbe(scope, this, {
        if (primary.catalogGeneration != catalogPrimary.catalogGeneration || catalogPrimary.switching) null else stems.binding
    }, {
        splOwner == null && stems.host.run == null && stemTransportIdle() && stems.wear?.reading(now()) != true && stems.window == null
    }, { body, permit -> stemWrite(StemProbe.envelope(nextSequence(), body), permit) }, stemIdle, primaryGeneration = { primary.generation })

    private val wearMonitor = WearMonitor(this, route, ::now, stemIdle, ::wearReadAllowed) { body, permit ->
        stemWrite(StemProbe.envelope(nextSequence(), body), permit)
    }

    fun setStemRole(role: Int?) = route.setRole(role)

    fun noteWearPacket(packet: ByteArray) {
        stems.window?.events?.note(packet, primary, now())
    }

    fun checkWearGate(primaryGeneration: Long, providerGeneration: Long) {
        stems.window?.checkGate(primaryGeneration, providerGeneration)
    }

    fun observeWear(follow: Boolean) = wearMonitor.observe(follow, ::currentStemReading, ::refreshVisibleStems)

    // Capture the route shown when the user tapped. The Android idle query must stay outside the lock.
    fun readWearState(primaryGeneration: Long, providerGeneration: Long) {
        val expected = primary
        if (expected.generation != primaryGeneration) return
        scope.launch {
            val idle = stemIdle()
            synchronized(this@RTBuddyManager) {
                syncStemPrimary()
                val reader = stems.wear ?: return@synchronized
                if (stems.window != null) return@synchronized
                if (reader.generation != providerGeneration || primary !== expected || !stems.observed)
                    return@synchronized
                val request = reader.request(now(), idle && wearReadAllowed(expected)) ?: return@synchronized
                val sent = stemWrite(StemProbe.envelope(nextSequence(), request)) {
                    wearReadAllowed(expected) && stems.wear === reader && reader.reading(now())
                }
                if (!sent) reader.failed()
            }
        }
    }

    private fun wearReadAllowed(expected: StemRoute.Primary): Boolean {
        if (primary !== expected || expected.switching || !stems.observed) return false
        return stemProbe.state.value.canReadWear && stemTransportIdle()
    }

    private fun stemTransportIdle(ownPlayback: Boolean = false): Boolean {
        val motionIdle = !motionWanted && !motionStopping && !stopRetry
        val idle = !suspended && !primary.inCase && !heartWanted
        val available = !closed && isCurrent() && stemAllowed()
        if (!motionIdle) return false
        return idle && available && (if (ownPlayback) meterPlaybackAllowed() else stemProbeAllowed())
    }

    private fun stopStemProbe() { stemProbe.stop() }
    fun retireStemProvider() = route.retireStemProvider()
    fun stemPrimarySettled(changed: Boolean = false) = route.stemPrimarySettled(changed)
    fun setStemInCase(value: Boolean) = route.setStemInCase(value)
    private fun syncStemPrimary() = route.sync(descriptorsRequested)

    // Called with the sensor monitor held. Losing a primary must not end the viewer.
    internal fun currentSplNoise(): SplNoise? {
        if (closed || !isCurrent() || !stems.spl.observed || remoteAllowed()) return null
        syncStemPrimary()
        val owner = catalogPrimary
        if (suspended || owner.switching || owner.inCase || owner !== primary) return null
        return stems.spl.snapshot(owner, now())
    }

    // An outstanding Stop can still own the address after the last viewer leaves.
    internal fun matchingSplProvider(service: Int, generation: Long): Boolean {
        if (closed || !isCurrent() || remoteAllowed()) return false
        syncStemPrimary()
        return !catalogPrimary.switching && stems.spl.service == service &&
            stems.spl.generation == generation && catalogPrimary === primary
    }

    fun observeSplNoise(): Flow<SplNoise> = stems.spl.observe(this) {
        if (closed || !isCurrent()) null else {
            val live = currentSplNoise() ?: SplNoise(primaryGeneration = primary.generation)
            // The one-use timer is consumed at submission, even when the player gets no feed.
            if (timerUncertain || (MeterSource.BANDS to MeterTask.MODE_PLAYBACK) in attemptedMeters)
                live.copy(playbackCheckSpent = true) else live
        }
    }

    private var splOwner: SplNoise? = null

    // Private bench only. No GET exists for this timer. Never replace an observed stream,
    // never retry Start, and attempt Stop even when a write has an ambiguous result.
    // Both features use the same acknowledgement. A failed or interrupted exchange
    // locks out further requests until the control link is replaced.
    private enum class MeterTask { NORMAL, ROOM, SILENT_MODE, EIGHT_KHZ, MODE_PLAYBACK }
    private val attemptedMeters = mutableSetOf<Pair<MeterSource, MeterTask>>()
    private var timerUncertain = false
    internal suspend fun checkHostMeter(
        compare: (suspend (MeterFeed) -> Unit)? = null, source: MeterSource = MeterSource.BANDS,
        room: Boolean = false, silentMode: Boolean = false,
        eightKhz: Boolean = false, modePlayback: Boolean = false,
        onConfirmedStop: (() -> Unit)? = null, allowed: () -> Boolean,
    ): String {
        val meter = stems.host
        val owner = primary
        require(!silentMode || room && source == MeterSource.BANDS && compare != null)
        require(!(eightKhz || modePlayback) ||
            (!room && eightKhz != modePlayback && source == MeterSource.BANDS && compare != null))
        val trial = source to when {
            modePlayback -> MeterTask.MODE_PLAYBACK
            eightKhz -> MeterTask.EIGHT_KHZ
            silentMode -> MeterTask.SILENT_MODE
            room -> MeterTask.ROOM
            else -> MeterTask.NORMAL
        }
        fun ready(playing: Boolean = false) = primary === owner && catalogPrimary === owner && !owner.switching &&
            stemTransportIdle(playing) && !remoteAllowed() && splOwner == null && stems.window == null &&
            stemProbe.state.value.canReadWear && allowed()
        val window = synchronized(this) {
            syncStemPrimary()
            val provider = meter.provider ?: return "No verified HostLibHID on this connection."
            if (timerUncertain || trial in attemptedMeters || meter.run != null || !ready())
                return "Busy or already checked on this connection."
            HostLibMeter.Window(provider, collect = compare != null, source = source).also { meter.run = it }
        }
        try {
            delay(1_200)
            if (!stemIdle()) return "Audio busy. No timer sent."
            synchronized(this) {
                if (window.passive > 0) return "Reports already running. No timer sent.\n${window.summary()}"
                if (!ready() || meter.provider !== window.owner) return "Route changed. No timer sent."
                val start = StemProbe.envelope(nextSequence(), window.owner.timer(true, source))
                window.started = stemWrite(start) {
                    if (!ready() || window.passive > 0 || meter.provider !== window.owner) false
                    else {
                        attemptedMeters.add(trial)
                        window.attempted = true
                        timerUncertain = true
                        true
                    }
                }
            }
            try {
                var remaining = 16
                while (window.started && remaining-- > 0) {
                    delay(250)
                    if (!synchronized(this) { ready() && meter.provider === window.owner } || !stemIdle()) break
                    if (compare != null && synchronized(this) { window.healthy(now()) }) {
                        // The room task keeps the idle requirement throughout the check.
                        val feed = MeterFeed {
                            synchronized(this) {
                                if (meter.run === window && meter.provider === window.owner &&
                                    ready(playing = !room) && window.healthy(now())) window.drain() else null
                            }
                        }
                        // Mode readback can include several round trips on either edge.
                        val budget = if (silentMode) 32_000L else if (room) 21_000L else 56_000L
                        if (feed.drain() != null) withTimeoutOrNull(budget) { compare(feed) }
                        break
                    }
                }
            } finally {
                synchronized(this) { stopHostMeter() }
            }
            if (window.attempted) delay(1_200)
            val (summary, confirmed) = synchronized(this) {
                val stopped = window.confirmedStop() && meter.provider === window.owner && owner === primary
                if (stopped) timerUncertain = false
                window.summary() to stopped
            }
            if (confirmed) onConfirmedStop?.invoke()
            return summary
        } finally {
            synchronized(this) {
                try { stopHostMeter() } finally { meter.run = null }
            }
        }
    }

    // Synchronous cleanup. A cancelled UI job cannot skip this write. A retired
    // provider's number may now address another sensor, so never follow a remap.
    private fun stopHostMeter() {
        val window = stems.host.run ?: return
        if (!window.attempted || window.stopping) return
        window.stopping = true
        fun same() = !closed && isCurrent() && primary.catalogGeneration == catalogPrimary.catalogGeneration &&
            !primary.switching && stems.host.provider === window.owner
        if (same()) window.stopped = stemWrite(
            StemProbe.envelope(nextSequence(), window.owner.timer(false, window.source)), ::same)
    }

    @Synchronized
    internal fun noiseReady(expected: SplNoise, ownPlayback: Boolean = false): Boolean {
        val live = currentSplNoise() ?: return false
        return live.sameProvider(expected) &&
            stemTransportIdle(ownPlayback) && stemProbe.state.value.canReadWear && stems.window == null
    }

    internal suspend fun measureNoise(expected: SplNoise, allowed: () -> Boolean, heartbeat: () -> Boolean,
                                      progress: (NoiseCheck) -> Unit): NoiseCheck {
        synchronized(this) {
            if (splOwner != null || !noiseReady(expected)) return NoiseCheck(NoisePhase.BUSY)
            splOwner = expected
            stems.spl.resetAnalysis()
        }
        try {
            return SplWindow({ synchronized(this) { currentSplNoise() } }, { allowed() && noiseReady(expected) })
                .measure(expected, heartbeat, progress)
        } finally {
            synchronized(this) {
                if (primary.generation == expected.primaryGeneration &&
                    stems.spl.generation == expected.providerGeneration) stems.spl.resetAnalysis()
                splOwner = null
            }
        }
    }

    // Only the open viewer may request a replacement catalog. An unsolicited pair wins.
    // Check Android audio on a worker without holding either transport lock.
    private fun refreshVisibleStems() {
        val expected = synchronized(this) {
            syncStemPrimary()
            if (route.refreshAfter == 0L || now() < route.refreshAfter) return
            route.refreshAfter = now() + 1_000L
            if (!canDiscoverStemProviders() || !stemAllowed() || !stemProbeAllowed()) return
            catalogPrimary
        }
        if (!stemIdle()) return
        synchronized(this) {
            if (!canDiscoverStemProviders() || !stemAllowed() || !stemProbeAllowed()) return
            if (primary !== expected || route.refreshAfter == 0L || !stems.observed) return
            route.refreshAfter = 0L
            onStemRefresh(queryDescriptors())
        }
    }

    private fun currentStemReading(): StemTelemetry? {
        if (closed || !isCurrent()) return null
        syncStemPrimary()
        return route.reading(suspended, stemAllowed)
    }

    fun observeStemTelemetry(): Flow<StemTelemetry> = route.observe(this, ::currentStemReading, ::refreshVisibleStems)

    init {
        scope.launch {
            while (isActive && isCurrent()) {
                delay(250)
                synchronized(this@RTBuddyManager) {
                    if (closed || !isCurrent()) return@synchronized
                    reconcileHeadTracking()
                    if (stopRetry && isCurrent()) { stopRetry = false; stopMotion(retry = true) }
                    if (motionWanted && !suspended) {
                        if (motionLive == null) startMotion()
                        val silence = now() - maxOf(motionSince, lastMotion)
                        if (directedMotion && !directedMotionRejected && !motionStopping && motionFifoAck == null && lastMotion == 0L &&
                            silence >= DIRECTED_MOTION_TIMEOUT_MS) {
                            // A FIFO acknowledgement alone does not establish that the directed route delivers poses.
                            directedMotionRejected = true
                            stopMotion()
                            onMotionState(BuddyState.WAITING)
                            if (motionLive == null) startMotion()
                        } else if (silence >= 5_000) {
                            clearMotionRequest()
                            stopMotion()
                            onMotionState(BuddyState.INACTIVE)
                        }
                    }
                }
            }
            close()
        }
    }

    @Synchronized
    fun canDiscoverStemProviders(reopen: Boolean = false): Boolean {
        if (splOwner != null || stems.host.run != null) return false
        if (closed || suspended || !isCurrent()) return false
        if (motionWanted || motionStopping || stopRetry) return false
        if (heartWanted) return false
        syncStemPrimary()
        if (catalogPrimary.inCase) return false
        return when (stemProbe.state.value) {
            StemTestState.READY, StemTestState.BUSY ->
                if (reopen) catalogPrimary.switching else !catalogPrimary.switching && stems.binding == null
            StemTestState.COMPLETE, StemTestState.FAILED, StemTestState.STOPPED -> reopen
            else -> false
        }
    }

    @Synchronized
    fun requestDescriptors(): Boolean {
        if (closed || descriptorsRequested || !isCurrent() || remoteAllowed()) return false
        syncStemPrimary()
        descriptorsRequested = queryDescriptors()
        return descriptorsRequested
    }

    private fun queryDescriptors() = sendSensorData(
        SensorDataWX.newBuilder().setRequestAllDescriptors(RequestAllDescriptors.getDefaultInstance()).build())

    fun feed(chunk: ByteArray, readAtNanos: Long = 0) {
        val timing = sourceTiming?.takeIf { readAtNanos > 0 }
        val attemptedAt = if (timing != null) sourceClockNanos.asLong else 0
        timing?.dispatch(readAtNanos, attemptedAt)
        synchronized(this) {
            val enteredAt = if (timing != null) sourceClockNanos.asLong else 0
            timing?.feedEntered(attemptedAt, enteredAt)
            var completed = false
            try {
                feedLocked(chunk, readAtNanos)
                completed = true
            } finally {
                onReadFinished(completed)
                timing?.feedFinished(enteredAt, sourceClockNanos.asLong)
            }
        }
    }

    private fun feedLocked(chunk: ByteArray, readAtNanos: Long) {
        if (closed || !isCurrent()) return
        timed(MotionSourceTiming.Stage.RECONCILE) { reconcileHeadTracking(updateInterval = false) }
        for (frame in timed(MotionSourceTiming.Stage.PARSE) { frames.feed(chunk) }) {
            val packet = try { timed(MotionSourceTiming.Stage.PARSE) { RTBuddyPacket.parse(frame) } }
                catch (_: Exception) {
                    if (stems.host.run != null && !remoteAllowed()) {
                        syncStemPrimary()
                        if (!catalogPrimary.switching && frame[8].toInt() == 16) {
                            stems.host.run?.noteFrame(frame.size, failed = true)
                            stems.host.inspectRejectedFrame(frame, now())
                        }
                    }
                    continue
                }
            val remote = packet.rtBuddyPayload as? RemoteHidBuddyPayload
            if (remote != null) {
                if (remoteAllowed()) receiveRemote(remote.data, readAtNanos)
                continue
            }
            if (remoteAllowed()) continue
            val data = (packet.rtBuddyPayload as? SensorDataWxBuddyPayload)?.data ?: continue
            stems.host.run?.noteFrame(frame.size, failed = false)
            receiveStemPacket(data, packet.payload)
            val batch = timed(MotionSourceTiming.Stage.PARSE) { reports.receive(data, legacyMotion()) }
            if (data.hasStartAck() || data.hasCommandAck() || data.hasServiceSettings())
                sourceTiming?.motionControlReceived(data, reports.motionService, readAtNanos)
            if (batch.mappingChanged) sourceTiming?.mappingChanged(
                batch.motionMappingChanged, batch.heartRateMappingChanged, sourceClockNanos.asLong)
            if (batch.motionMappingChanged) {
                sourceTiming?.motionStopped()
                cancelMotionFifoAck()
                awaitingDirectedCapability = false
                // The previous address can now name another sensor; never send it a delayed Stop.
                motionLive = null
                motionAppliedIntervalUs = null
                motionStopping = false
                stopRetry = false
                motionSince = now()
                lastMotion = 0
                if (motionWanted) onMotionState(BuddyState.WAITING)
            }
            if (batch.heartRateMappingChanged) {
                lastHeartNanos = 0
                if (heartWanted) onHeartRateState(BuddyState.WAITING)
            }
            if (batch.motionMappingChanged) {
                startMotion()
            } else if (motionFifoAck != null && data.hasStartAck() && data.startAck.serviceValue == motionLive) {
                cancelMotionFifoAck()
                startMotionInterval(requireNotNull(motionLive))
            }
            if (suspended) continue
            val motionReady = motionWanted && !motionStopping && motionFifoAck == null
            if (motionReady && batch.motions.isNotEmpty()) {
                lastMotion = now()
                timed(MotionSourceTiming.Stage.ACTIVE_CALLBACK) { onMotionState(BuddyState.ACTIVE) }
                for (motion in batch.motions) {
                    timed(MotionSourceTiming.Stage.MOTION_CALLBACK) { onMotion(motion, readAtNanos) }
                    sourceTiming?.motionPublished(motion.report, readAtNanos, sourceClockNanos.asLong, primary)
                }
            }
            if (heartWanted && batch.heartRate != null) {
                lastHeartNanos = sourceClockNanos.asLong
                onHeartRateState(BuddyState.ACTIVE)
                onHeartRate(batch.heartRate)
            }
        }
    }

    private fun receiveStemPacket(data: SensorDataWX, payload: ByteArray) {
        // Catalog changes must invalidate old requests even after the viewer closes.
        // Avoid resolving the device's firmware on every ordinary motion sample.
        syncStemPrimary()
        val inputOrReply = data.hasCommand() || data.unknownFields.hasField(11)
        val watching = stems.observed && !suspended && !catalogPrimary.inCase && inputOrReply
        if (data.sensorDescriptorCount > 0 && (data.logType == 1 || data.logType == 3))
            onDescriptors(data.logType, data.seq, data.sensorDescriptorCount)
        if (!catalogPrimary.switching) {
            val noise = stems.spl.observed && !suspended && !catalogPrimary.inCase
            stems.receive(
                data, payload, if (watching || noise || stems.host.run != null) now() else 0L, watching && stemAllowed(),
                gestureOwner = stemProbe.gestureOwner,
                splAllowed = noise,
            )
            if (stems.binding != null) route.refreshAfter = 0L
        }
        stemProbe.receive(payload)
    }

    private fun receiveRemote(body: ByteArray, readAtNanos: Long) {
        val packets = timed(MotionSourceTiming.Stage.PARSE) { RemoteHid.packets(body) } ?: return
        for (packet in packets) {
            if (packet.device == 0 || packet.response || packet.status) continue
            val connects = packet.kind == 0 && RemoteHid.motionDescriptor(packet.payload)
            if (connects || (packet.device == remoteService && packet.kind in setOf(0, 1))) {
                sourceTiming?.motionStopped()
                // A replacement address may name another sensor; never send the previous address a Stop.
                val same = connects && remoteService == packet.device && motionLive == packet.device
                if (same) stopMotion()
                remoteService = packet.device.takeIf { connects }
                if (!same) {
                    awaitingDirectedCapability = false
                    motionLive = null
                    motionAppliedIntervalUs = null
                    motionStopping = false
                    stopRetry = false
                }
                motionSince = now()
                lastMotion = 0
                if (motionWanted) onMotionState(BuddyState.WAITING)
                if (motionWanted && !suspended) startMotion()
            }
            if (packet.kind == 2 && packet.device == remoteService && motionLive == packet.device &&
                packet.payload.size == 58 && motionWanted && !suspended && !motionStopping) {
                val report = timed(MotionSourceTiming.Stage.PARSE) {
                    MotionReport.parse(packet.payload, packet.timestampNs)
                } ?: continue
                lastMotion = now()
                timed(MotionSourceTiming.Stage.ACTIVE_CALLBACK) { onMotionState(BuddyState.ACTIVE) }
                timed(MotionSourceTiming.Stage.MOTION_CALLBACK) {
                    onMotion(SensorReports.Motion(report.gyroRaw[1], report.gyroRaw[2]).also { it.report = report }, readAtNanos)
                }
                sourceTiming?.motionPublished(report, readAtNanos, sourceClockNanos.asLong, primary)
            }
        }
    }

    private inline fun <T> timed(stage: MotionSourceTiming.Stage, block: () -> T): T {
        val timing = sourceTiming ?: return block()
        return timing.measure(stage, sourceClockNanos, block)
    }

    @Synchronized
    fun setHeadTrackingEnabled(enabled: Boolean, owner: Any = legacyMotionOwner, interval: Duration? = null): Boolean {
        if (enabled && stems.host.run != null) return false
        if (closed || !isCurrent()) return false
        val us = interval?.inWholeMicroseconds
        // This is a bounded request, not a claim about the firmware's minimum interval.
        if (enabled && us != null && (us !in 5_000..1_000_000 || interval != us.microseconds)) return false
        val previous = motionOwners.request(owner)
        val request = motionOwners.set(owner, enabled, us?.toInt())
        val accepted = reconcileHeadTracking() && (!enabled || motionOwners.request(owner) === request)
        if (!accepted && enabled) {
            // A failed rate change must not replace another client's live stream or claim.
            motionOwners.restore(owner, requireNotNull(request), previous)
        }
        return accepted
    }

    @Synchronized
    fun reconcileHeadTracking(updateInterval: Boolean = true): Boolean {
        if (closed || !isCurrent()) return false
        val wanted = motionOwners.wanted()
        // Incoming samples must not turn a failed rate restoration into packet-rate retries.
        if (motionWanted == wanted) {
            if (!updateInterval) return true
            // The first native capability receipt can arrive after this subscription starts.
            if (awaitingDirectedCapability && directedMotionAllowed()) {
                stopMotion()
                if (motionLive == null) startMotion()
            }
            return applyMotionInterval()
        }
        motionWanted = wanted
        if (wanted) {
            stemProbe.stop()
            if (motionStopping) stopMotion()
            motionSince = now()
            lastMotion = 0
            onMotionState(BuddyState.WAITING)
            if (!suspended) startMotion()
        } else {
            stopMotion()
            onMotionState(BuddyState.INACTIVE)
        }
        return true
    }

    @Synchronized
    fun stopAllHeadTracking() {
        if (closed || !isCurrent()) return
        motionOwners.clear()
        reconcileHeadTracking()
    }

    @Synchronized
    fun setHeartRateEnabled(enabled: Boolean): Boolean {
        if (closed || !isCurrent()) return false
        if (stems.host.run != null) return false
        heartWanted = enabled
        heartJob?.cancel()
        heartJob = null
        if (enabled) {
            stemProbe.stop()
            onHeartRateState(BuddyState.WAITING)
            if (!suspended) startHeartCampaign()
        } else {
            stopHeartWire()
            onHeartRateState(BuddyState.INACTIVE)
        }
        return true
    }

    @Synchronized
    fun setSuspended(value: Boolean) {
        if (closed || suspended == value) return
        suspended = value
        if (value) {
            stems.spl.clearSamples()
            stems.clearSamples()
            stemProbe.stop()
            stopMotion()
            heartJob?.cancel()
            heartJob = null
            if (heartWanted) stopHeartWire()
            if (motionWanted) onMotionState(BuddyState.WAITING)
            if (heartWanted) onHeartRateState(BuddyState.WAITING)
        } else {
            motionSince = now()
            lastMotion = 0
            if (motionWanted) startMotion()
            if (heartWanted) startHeartCampaign()
        }
    }

    private fun legacyMotion(): Int? = if (remoteAllowed() || reports.motionDescriptorSeen) null else firmwareMajor()?.let { if (it >= 8) 16 else 14 }

    private fun startMotion() {
        if (motionLive != null || suspended || !motionWanted || !isCurrent()) return
        if (remoteAllowed()) {
            val service = remoteService
            if (service == null) {
                if (!remoteRequested) {
                    remoteRequested = sendRaw(RemoteHid.connect(nextSequence()))
                    if (!remoteRequested) { clearMotionRequest(); onMotionState(BuddyState.INACTIVE) }
                }
                return
            }
            motionLive = service
            motionRemote = true
            val period = motionIntervalUs ?: 40_000
            if (!sendRaw(RemoteHid.feature(nextSequence(), service, 1, period))) {
                clearMotionRequest()
                stopMotion()
                onMotionState(BuddyState.INACTIVE)
                return
            }
            motionAppliedIntervalUs = period
            sourceTiming?.motionStarted(period, sourceClockNanos.asLong)
            motionSince = now()
            return
        }
        val service = reports.motionService ?: legacyMotion()?.takeUnless { it == reports.heartRateService } ?: return
        val native = reports.motionService != null
        motionLive = service
        motionNative = native
        motionRemote = false
        val motion6 = native && service == SensorServiceType.DEVMOTION6.number
        directedMotion = motion6 && !directedMotionRejected && directedMotionAllowed()
        awaitingDirectedCapability = motion6 && !directedMotionRejected && !directedMotion
        if (native && !motionCommand(service, 1, report = 4)) {
            failMotionStart()
            return
        }
        if (directedMotion) {
            motionFifoAck = scope.launch {
                delay(DIRECTED_FIFO_ACK_TIMEOUT_MS)
                synchronized(this@RTBuddyManager) {
                    if (closed || !isCurrent() || motionFifoAck !== coroutineContext[Job]) return@synchronized
                    motionFifoAck = null
                    directedMotionRejected = true
                    directedMotion = false
                    if (motionCommand(service, 1, report = 4)) startMotionInterval(service)
                    else failMotionStart()
                }
            }
            return
        }
        startMotionInterval(service)
    }

    private fun startMotionInterval(service: Int) {
        val period = interval(motionNative)
        if (!motionCommand(service, period)) {
            failMotionStart()
            return
        }
        motionAppliedIntervalUs = period
        sourceTiming?.motionStarted(period, sourceClockNanos.asLong)
        motionSince = now()
    }

    private fun failMotionStart() {
        clearMotionRequest()
        stopMotion()
        onMotionState(BuddyState.INACTIVE)
    }

    private fun stopMotion(retry: Boolean = false) {
        awaitingDirectedCapability = false
        cancelMotionFifoAck()
        sourceTiming?.motionStopped()
        remoteRequested = false
        val service = motionLive ?: return
        val sent = if (motionRemote) {
            !remoteAllowed() || service != remoteService || sendRaw(RemoteHid.feature(nextSequence(), service, 1, 0))
        } else if (service == (reports.motionService ?: legacyMotion())) {
            val fifo = !motionNative || motionCommand(service, 10, report = 4)
            motionCommand(service, 0) && fifo
        } else true
        motionStopping = !sent
        if (sent) { motionLive = null; motionAppliedIntervalUs = null; stopRetry = false }
        else if (!retry) stopRetry = true
        lastMotion = 0
    }

    private fun cancelMotionFifoAck() {
        motionFifoAck?.cancel()
        motionFifoAck = null
    }

    private fun clearMotionRequest() {
        if (isCurrent()) motionOwners.clear()
        motionWanted = false
    }

    private fun interval(native: Boolean): Int {
        val baseline = (motionIntervalUs ?: if (native) 20_000 else 40_000)
            .coerceAtLeast(if (native) 20_000 else 40_000)
        // Only an identified native WX stream gets temporary owner rates. Legacy and
        // RemoteHID retain their existing rate policy.
        return if (native) minOf(baseline, motionOwners.fastestIntervalUs() ?: baseline) else baseline
    }

    private fun applyMotionInterval(): Boolean {
        val service = motionLive ?: return true
        if (suspended || motionFifoAck != null) return true
        if (motionStopping) return false
        val period = if (motionRemote) motionIntervalUs ?: 40_000 else interval(motionNative)
        if (period == motionAppliedIntervalUs) return true
        val sent = if (motionRemote) sendRaw(RemoteHid.feature(nextSequence(), service, 1, period))
            else motionCommand(service, period)
        if (sent) {
            motionAppliedIntervalUs = period
            sourceTiming?.motionIntervalChanged(period, sourceClockNanos.asLong)
        }
        // Releases remain authoritative on failure; reconciliation retries restoration.
        return sent
    }

    @Synchronized
    fun setMotionInterval(interval: Duration): Boolean {
        val us = interval.inWholeMicroseconds
        if (closed || !isCurrent() || motionStopping || us !in 20_000..1_000_000 || us % 1000 != 0L) return false
        val previous = motionIntervalUs
        motionIntervalUs = us.toInt()
        if (!applyMotionInterval()) { motionIntervalUs = previous; return false }
        return true
    }

    private fun startHeartCampaign() {
        val epoch = ++heartEpoch
        heartJob?.cancel()
        heartJob = scope.launch {
            fun wanted() =
                epoch == heartEpoch && !closed && heartWanted && !suspended && isCurrent()
            // Stop and suspend use this monitor too. Never queue a retired start behind their Stop.
            fun sendIfCurrent(send: () -> Boolean) = synchronized(this@RTBuddyManager) {
                wanted() && send()
            }
            try {
                repeat(2) { attempt ->
                    for ((packet, pause) in HEART_INIT) {
                        if (!sendIfCurrent { sendRaw(packet) }) return@launch
                        delay(pause)
                    }
                    if (!sendIfCurrent { sendRaw(byteArrayOf(4, 0, 4, 0, 9, 0, 0x30, 1, 0, 0, 0)) }) return@launch
                    delay(120)
                    if (!sendIfCurrent { command(84, 1_000_000, logType = 2) }) return@launch
                    delay(120)
                    if (!sendIfCurrent { command(19, 1_000_000, logType = 2) }) return@launch
                    val started = sourceClockNanos.asLong
                    while (true) {
                        val retry = synchronized(this@RTBuddyManager) {
                            if (!wanted()) return@launch
                            if (sourceClockNanos.asLong - maxOf(started, lastHeartNanos) < 12_000_000_000L) false
                            else {
                                if (attempt != 0) return@launch // finally sends the last Stop
                                stopHeartWire()
                                onHeartRateState(BuddyState.WAITING)
                                true
                            }
                        }
                        if (retry) break
                        delay(250)
                    }
                }
            } finally {
                synchronized(this@RTBuddyManager) {
                    if (wanted()) {
                        stopHeartWire()
                        heartWanted = false
                        onHeartRateState(BuddyState.INACTIVE)
                    }
                }
            }
        }
    }

    private fun stopHeartWire() {
        command(84, 0, logType = 2)
        command(19, 0, logType = 2)
        if (!closed && isCurrent()) sendRaw(byteArrayOf(4, 0, 4, 0, 9, 0, 0x30, 2, 0, 0, 0))
        lastHeartNanos = 0
    }

    private fun motionCommand(service: Int, value: Int, report: Int = 1): Boolean =
        if (directedMotion) command(service or DIRECTED_MOTION_BIT, value, report, logType = 2)
        else command(service, value, report)

    @Synchronized
    private fun command(service: Int, value: Int, report: Int = 1, logType: Int = 0): Boolean {
        if (closed || !isCurrent() || service !in 1..127 || value < 0) return false
        val setting = SensorServiceSetting.newBuilder().setServiceValue(service).setSetting(2)
            .setConfiguration(ByteString.copyFrom(byteArrayOf(report.toByte()) + ByteArray(4) { (value ushr (it * 8)).toByte() }))
        val data = SensorDataWX.newBuilder().setServiceSettings(setting).setLogType(logType)
        return sendSensorData(data.build())
    }

    @Synchronized
    fun sendSensorData(data: SensorDataWX): Boolean {
        if (closed || !isCurrent()) return false
        return sendPacket(RTBuddyPacket.create(SensorDataWxBuddyPayload(data.toBuilder().setSeq(nextSequence()).build()), PacketDestination.DEVICE))
    }

    private fun nextSequence(): Int { sequence = (sequence + 1) and 127; return sequence }

    fun setSensorServiceReportInterval(sensorServiceType: SensorServiceType, interval: Duration): Boolean =
        interval.inWholeMicroseconds.takeIf { it in 0..Int.MAX_VALUE.toLong() }?.let {
            command(sensorServiceType.number, it.toInt())
        } ?: false

    @Synchronized
    override fun close() {
        if (closed) return
        stopHostMeter()
        closed = true
        stemProbe.close()
        stems.spl.retire()
        stems.clearSamples()
        cancelMotionFifoAck()
        sourceTiming?.motionStopped()
        scope.cancel()
        if (sharedMotionOwners == null) motionOwners.clear()
        motionWanted = false
        heartWanted = false
        onMotionState(BuddyState.INACTIVE)
        onHeartRateState(BuddyState.INACTIVE)
    }

    companion object {
        private const val DIRECTED_MOTION_BIT = 0x40
        private const val DIRECTED_FIFO_ACK_TIMEOUT_MS = 350L
        private const val DIRECTED_MOTION_TIMEOUT_MS = 2_000L
        private fun now() = System.nanoTime() / 1_000_000
        private val HEART_INIT = listOf(
            byteArrayOf(0, 0, 0, 0, 1, 0, 3, 0, 0, 0, 0, 0, 0, 0, 0, 0) to 180L,
            byteArrayOf(4, 0, 0, 0, 1, 0, 0) to 220L,
            byteArrayOf(0, 0, 4, 0, 1, 0, 3, 0, 0, 0, 0, 0, 0, 0, 0, 0) to 180L,
            byteArrayOf(4, 0, 4, 0, 1, 0, 0) to 220L,
        )
    }
}
