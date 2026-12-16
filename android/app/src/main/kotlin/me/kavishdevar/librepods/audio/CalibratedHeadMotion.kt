/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.audio

import android.os.SystemClock
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import me.kavishdevar.librepods.core.devices.AirPodsModel
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.utils.MotionSample
import me.kavishdevar.librepods.shizuku.HeadTrackerUhidProtocol
import me.kavishdevar.librepods.utils.NativeGameModeController
import kotlin.time.Duration.Companion.microseconds

private const val ATTITUDE_STALL_NANOS = 150_000_000L
private const val RATE_RETRY_STABLE_NANOS = 5_000_000_000L
private const val PUSH_INTERVAL_US = 10_000L
private const val POLL_INTERVAL_US = 20_000L
private enum class FastRateRetry { AVAILABLE, WAITING, SPENT }

internal class CalibratedHeadMotionFault(reason: String, val verifiedSensorGap: Boolean = false) : IllegalStateException(reason)

internal fun spatialPoseProfileKey(device: AppleDevice): SpatialPoseProfileKey? {
    val metadata = device.metadata.value
    val role = device.state.value.budRoleRaw.toList()
    if (metadata.model != AirPodsModel.AIRPODS_PRO_3 || role.firstOrNull() !in listOf(1, 2) ||
        metadata.modelNumber.isBlank() || metadata.version1.isBlank()) return null
    return SpatialPoseProfileKey(device.macAddress.value, role,
        spatialPoseModelIdentity(metadata.modelNumber), metadata.version1)
}

/** A renderer owns its source request; the caller guards the exact socket/profile/session identity. */
internal suspend fun streamCalibratedHeadMotion(device: AppleDevice, motion: Flow<MotionSample?>,
    profile: SpatialPoseProfile, discontinuity: Int, current: () -> Boolean,
    timing: HeadTrackingTiming = HeadTrackingTiming(), now: () -> Long = { SystemClock.elapsedRealtimeNanos() },
    tryFast: Boolean = true, onFallback: () -> Unit = {}, onFastRetry: () -> Unit = {},
    recovery: HeadMotionGapRecovery? = null,
    recoveryActive: () -> Boolean = { true },
    gameMode: StateFlow<NativeGameModeController.State>? = null,
    submit: (SpatialPose, Long) -> Unit) {
    val owner = Any()
    try {
        check(current()) { "owner_changed" }
        val startedAt = now()
        fun request(interval: Long) = current() && device.startHeadTracking(owner, interval.microseconds)
        val initiallyPlayingGame = gameMode?.value?.active == true
        val initialPoll = initiallyPlayingGame && request(POLL_INTERVAL_US)
        val fast = !initialPoll && tryFast && request(PUSH_INTERVAL_US)
        if (!initialPoll && !fast) {
            timing.fallingBack(now(), if (tryFast) "fast_request_refused" else "socket_fallback")
            onFallback()
            check(request(POLL_INTERVAL_US)) { "motion_unavailable" }
        }
        var interval = if (fast) PUSH_INTERVAL_US else POLL_INTERVAL_US
        var normalInterval = if (fast || initialPoll && tryFast) PUSH_INTERVAL_US else POLL_INTERVAL_US
        timing.begin(startedAt); timing.requested(interval, fallback = !fast && !initialPoll)
        val converter = SpatialPoseConverter(profile, discontinuity, fenceStartupZeros = true)
        if (initialPoll) converter.reprimeClock()
        var previousCounter: Long? = null
        var lastSubmittedReceipt = 0L
        var lastSubmittedTime = 0L
        var poseOffsetNs = 0L
        var rebasePoseTime = false
        var blockedSince: Long? = null
        val firstPose = kotlinx.coroutines.CompletableDeferred<Unit>()
        val lastAttitudeAt = AtomicLong()
        val steadyAttitudeSince = AtomicLong()
        val lastPoseAt = AtomicLong()
        val changedAt = AtomicLong(if (initialPoll) startedAt else 0)
        kotlinx.coroutines.coroutineScope {
            val rates = launch(Dispatchers.IO) {
                fun changeInterval(next: Long): Boolean {
                    if (interval == next) return true
                    val previousBoundary = changedAt.get()
                    // A watchdog fallback can replace the sensor clock even without Game Mode.
                    changedAt.set(Long.MAX_VALUE)
                    val at = now()
                    val written = request(next)
                    changedAt.set(if (written) maxOf(at, 1) else previousBoundary)
                    if (written) interval = next
                    return written
                }

                suspend fun waitForStall() {
                    while (current()) {
                        delay(25)
                        if (now() - lastAttitudeAt.get() >= ATTITUDE_STALL_NANOS) return
                    }
                }

                fun slowDown(reason: String): Long {
                    val at = now()
                    timing.fallingBack(at, reason, lastAttitudeAt.get())
                    onFallback()
                    check(changeInterval(POLL_INTERVAL_US)) { "motion_unavailable" }
                    normalInterval = POLL_INTERVAL_US
                    timing.requested(POLL_INTERVAL_US, fallback = true)
                    return at
                }

                // collectLatest cancels a steady wait on Game Mode changes. Keep the one
                // retry with the stream and restart the wait only after leaving Game Mode.
                var retry = FastRateRetry.AVAILABLE
                suspend fun retryAfterSteadyPolling(since: Long) {
                    while (current()) {
                        delay(250)
                        val at = now()
                        val steadySince = maxOf(steadyAttitudeSince.get(), since)
                        if (at - steadySince >= RATE_RETRY_STABLE_NANOS &&
                            at - lastAttitudeAt.get() < ATTITUDE_STALL_NANOS / 2) break
                    }
                    if (!current() || gameMode?.value?.active == true) return
                    retry = FastRateRetry.SPENT
                    if (!changeInterval(PUSH_INTERVAL_US)) return
                    normalInterval = PUSH_INTERVAL_US
                    timing.requested(PUSH_INTERVAL_US)
                    onFastRetry()
                    waitForStall()
                    if (current()) slowDown("attitude_stall")
                }

                var firstPolicy = true
                val policies = gameMode?.map { it.active }?.distinctUntilChanged() ?: flowOf(false)
                policies.collectLatest { active ->
                    val first = firstPolicy
                    firstPolicy = false
                    if (!current()) return@collectLatest
                    if (active) {
                        if (first && initiallyPlayingGame && !initialPoll) return@collectLatest
                        val wasRunning = lastPoseAt.get() > 0
                        if (!changeInterval(POLL_INTERVAL_US)) return@collectLatest
                        timing.requested(POLL_INTERVAL_US)
                        if (normalInterval != PUSH_INTERVAL_US) return@collectLatest

                        val boundary = maxOf(startedAt, changedAt.get())
                        val usable = withTimeoutOrNull(if (wasRunning) 150L else 3_000L) {
                            while (current() && lastPoseAt.get() <= boundary) {
                                if (wasRunning && now() - lastPoseAt.get() >= ATTITUDE_STALL_NANOS) break
                                delay(25)
                            }
                            current() && lastPoseAt.get() > boundary
                        } == true
                        if (usable) {
                            while (current() && now() - lastPoseAt.get() < ATTITUDE_STALL_NANOS) delay(25)
                        }
                        if (current() && changeInterval(PUSH_INTERVAL_US)) {
                            timing.fallingBack(now(), "game_poll_stalled", lastAttitudeAt.get())
                            timing.requested(PUSH_INTERVAL_US, fallback = true)
                        }
                        return@collectLatest
                    }

                    if (!changeInterval(normalInterval)) {
                        delay(250)
                        if (!changeInterval(normalInterval)) {
                            timing.requested(interval, fallback = true)
                            return@collectLatest
                        }
                    }
                    val normalSince = now()
                    timing.requested(normalInterval, fallback = normalInterval != PUSH_INTERVAL_US)
                    if (normalInterval != PUSH_INTERVAL_US) {
                        if (retry == FastRateRetry.WAITING) retryAfterSteadyPolling(normalSince)
                        return@collectLatest
                    }
                    // Cold audio startup can take ~1.8 s; leave 2 s for fallback within the sink's 5 s startup budget.
                    // A retained nonzero tail is not ready: startup zeros can still follow it.
                    val received = withTimeoutOrNull(3_000) { firstPose.await(); true } == true
                    if (received) waitForStall()
                    if (!current()) return@collectLatest
                    val slowedAt = slowDown(if (received) "attitude_stall" else "attitude_startup_timeout")
                    if (received && retry == FastRateRetry.AVAILABLE) {
                        retry = FastRateRetry.WAITING
                        retryAfterSteadyPolling(slowedAt)
                    }
                }
            }
            var appliedBoundary = if (initialPoll) startedAt else 0
            var receivedSample = false
            var sensorReset = false
            try {
                motion.collect { sample ->
                    // RTBuddy publishes null on WAITING/INACTIVE. A same-bud restart can reset
                    // both counters without replacing the socket. Ignore an initial null replay.
                    if (sample == null) {
                        if (receivedSample) {
                            sensorReset = true
                            recovery?.withheld()
                        }
                        return@collect
                    }
                    val callbackStartedAt = now()
                    try {
                        check(current()) { "owner_changed" }
                        val collectedAt = now()
                        if (sample.arrivalNs > collectedAt) throw CalibratedHeadMotionFault("host_clock_changed")
                        if (sample.arrivalNs < startedAt) return@collect
                        if (collectedAt - sample.arrivalNs > HeadTrackerUhidProtocol.FRESH_NANOS) {
                            timing.stale(); return@collect
                        }
                        val boundary = changedAt.get()
                        if (sample.arrivalNs < boundary) return@collect
                        if (sensorReset || appliedBoundary != boundary) {
                            val epoch = if (sensorReset) sample.arrivalNs else boundary
                            sensorReset = false
                            appliedBoundary = boundary
                            converter.reprimeClock()
                            previousCounter = null
                            lastAttitudeAt.set(epoch)
                            steadyAttitudeSince.set(epoch)
                            timing.begin(epoch)
                            rebasePoseTime = lastSubmittedTime > 0
                        }
                        receivedSample = true
                        var latest: SpatialPose? = null
                        for (index in 0..sample.earlierInRead.size) {
                            val item = sample.earlierInRead.getOrNull(index) ?: sample
                            val report = item.report
                            val duplicate = report.counter != null && report.counter == previousCounter
                            if (item.arrivalNs < boundary || duplicate) continue
                            previousCounter = report.counter
                            timing.sample(item, collectedAt)
                            val clockSwitchGrace = boundary > 0 &&
                                item.arrivalNs - boundary < HeadTrackerUhidProtocol.FRESH_NANOS
                            val pose = converter.accept(report, clockSwitchGrace)
                            if (converter.invalidated) throw CalibratedHeadMotionFault(converter.invalidReason ?: "motion_changed",
                                converter.verifiedSensorGap)
                            if (converter.acceptedAttitude) {
                                timing.validAttitude(collectedAt)
                                val previous = lastAttitudeAt.getAndSet(sample.arrivalNs)
                                if (previous == 0L || sample.arrivalNs - previous >= ATTITUDE_STALL_NANOS)
                                    steadyAttitudeSince.set(sample.arrivalNs)
                            }
                            // A clock reset at the end of a read also retires its queued old pose.
                            latest = pose
                        }
                        val pose = latest
                        // Both sinks require increasing timestamps, even when one read contains multiple reports.
                        if (pose != null && sample.arrivalNs > lastSubmittedReceipt && changedAt.get() == boundary) {
                            // Keep source epochs ordered on the Bluetooth receipt clock when the producer changes.
                            val nextTime = if (rebasePoseTime || pose.timestampNs + poseOffsetNs <= lastSubmittedTime) {
                                val time = lastSubmittedTime + (sample.arrivalNs - lastSubmittedReceipt)
                                poseOffsetNs = time - pose.timestampNs
                                rebasePoseTime = false
                                time
                            } else pose.timestampNs + poseOffsetNs
                            try {
                                submit(if (nextTime == pose.timestampNs) pose else pose.copy(timestampNs = nextTime),
                                    sample.arrivalNs)
                                blockedSince = null
                            } catch (e: android.system.ErrnoException) {
                                if (e.errno != android.system.OsConstants.EAGAIN) throw e
                                val since = blockedSince ?: collectedAt.also { blockedSince = it }
                                if (collectedAt - since >= HeadTrackerUhidProtocol.FRESH_NANOS) throw e
                                return@collect
                            }
                            lastSubmittedReceipt = sample.arrivalNs
                            lastSubmittedTime = nextTime
                            lastPoseAt.set(sample.arrivalNs)
                            firstPose.complete(Unit)
                            val submittedAt = now()
                            timing.poseSubmitted(submittedAt)
                            recovery?.let { budget ->
                                if (recoveryActive()) budget.submitted(sample.arrivalNs, submittedAt)
                                else budget.withheld()
                            }
                        }
                    } finally { timing.collectorFinished(callbackStartedAt, now()) }
                }
                error("motion_ended")
            } finally { rates.cancelAndJoin() }
        }
    } finally { device.stopHeadTracking(owner) }
}
