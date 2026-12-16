/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.utils

internal data class GameControlOwner(val peer: List<Int>, val session: Long, val socket: Any,
    val remoteMediaGeneration: Long = 0, val ownerGeneration: Long = 0)
internal data class GameNativeHold(val serial: Long, val server: String?)
internal data class GameNativeReceipt(
    val host: NativeGameModePolicy.Host, val supported: Boolean = false, val busy: Boolean = false,
    val phase: Int = 0, val serial: Long = 0, val submittedSerial: Long = 0, val holding: Boolean = false,
    val baselineKnown: Boolean = false, val baseline: Int = 0, val currentKnown: Boolean = false,
    val current: Int = 0, val restorePending: Boolean = false, val encoderGeneration: Long = 0,
    val acl: Int = 0xffff, val requestPeer: List<Int> = emptyList(), val requestMedia: Long = 0,
    val requestEncoder: Long = 0, val requestAcl: Int = 0xffff,
    val clockRequest: Long = 0, val clockPending: Boolean = false, val clockPhase: Int = 0,
    val clockSerial: Long = 0, val clockEncoder: Long = 0, val clockPeer: List<Int> = emptyList(),
    val clockInterval: Int = 10, val observedMs: Long = 0, val leaseDeadlineMs: Long = 0,
    val noControllerMutation: Boolean = false,
    val server: String? = null, val lease: Long = 0, val operation: Int = 0,
    val routeValid: Boolean = false, val mediaCid: Int = 0, val startedNs: Long = 0,
    val clockSettled: Boolean = false, val keepFlushBaseline: Boolean? = null, val shortMotionPublished: Boolean = false,
    val senderGapEndUs: Long? = null, val senderGapUs: Long = 0,
    val expiredSourceUnits: Long? = null,
    val scoResumes: Long = 0,
) {
    val restored get() = !busy && !holding && !restorePending && !clockPending && clockInterval == 10 &&
        baselineKnown && currentKnown && baseline == current
    fun hasExpectedFlush(legacyKeepBaseline: Boolean) = currentKnown &&
        if (keepFlushBaseline ?: legacyKeepBaseline) baselineKnown && current == baseline else current == 96
    val clockNormal get() = !clockPending && clockPhase !in 2..3 && clockInterval == 10 && clockSettled
    val nativeIdle get() = !busy && !holding && !restorePending && clockNormal
    fun needsNormal(previous: GameNativeReceipt?, nowMs: Long, interrupted: Boolean): Boolean {
        val newStream = routeValid && host.startedMs > 0 && previous?.sameReceiverRoute(this) != true
        val settling = nowMs - host.startedMs in 0 until NativeGameModePolicy.SETTLE_MS
        return !host.streaming || host.scoOrMicrophone || newStream || settling || interrupted
    }
    // A whole Stop/Start or SCO call can fit between polls. The retired hold
    // cannot pace the current audio, even if the native channel survived.
    fun succeeds(saved: NativeGameRestoreRecord?, original: GameNativeReceipt?) =
        saved != null && original != null && routeValid && host.streaming && host.peer == saved.peer &&
            (startedNs > saved.startedNs || (scoResumes > original.scoResumes && saved.matches(this)))
    fun sameRequest(original: GameNativeReceipt?, holdSerial: Long) =
        original != null && server == original.server && serial == holdSerial && requestPeer == original.host.peer &&
            requestMedia == original.host.mediaGeneration && requestEncoder == original.encoderGeneration &&
            requestAcl == original.acl
    fun sameRestartRoute(previous: GameNativeReceipt?) = previous != null && !host.scoOrMicrophone &&
        previous.serial == serial && previous.lease == lease && previous.sameReceiverRoute(this)
    fun waitingIssue(targetMs: Int) = when {
        !host.streaming -> NativeGameModeController.Issue.WAITING_FOR_AUDIO
        host.delayTenths !in (targetMs * 10)..65534 -> NativeGameModeController.Issue.WAITING_FOR_TIMING
        else -> NativeGameModeController.Issue.WAITING_FOR_AUDIO
    }
    fun sameReceiverRoute(other: GameNativeReceipt) = encoderGeneration == other.encoderGeneration && sameStream(other)
    fun sameStream(other: GameNativeReceipt) = server == other.server && host.peer == other.host.peer &&
        host.mediaGeneration == other.host.mediaGeneration &&
        acl == other.acl && mediaCid == other.mediaCid && startedNs == other.startedNs &&
        host.streaming == other.host.streaming && scoResumes == other.scoResumes
}
internal data class GameTargetWrite(val sent: Boolean, val observedAfterMs: Long,
    val observedAfterNs: Long = observedAfterMs * 1_000_000, val mayHaveReachedRemote: Boolean = true,
    val preflight: GameNativeReceipt? = null) {
    // Stop can retire the encoder while cleanup still owns the original Prepare.
    // Only the route seen just before the socket write can acknowledge that write.
    fun confirmed(expected: NativeGameModePolicy.Owner, value: GameNativeReceipt, nowMs: Long,
        restoring: Boolean): Boolean {
        if (!sent && !mayHaveReachedRemote) return false
        if (preflight == null || !preflight.sameReceiverRoute(value)) return false
        val before = preflight.host.delaySerial
        return if (restoring) NativeGameModePolicy.freshRestoreReport(expected, expected.controlSession,
            value.host, before, observedAfterMs, nowMs, observedAfterNs)
        else NativeGameModePolicy.freshReport(expected, expected.controlSession,
            value.host, before, observedAfterMs, nowMs, observedAfterNs)
    }
    fun explicitZero(expected: NativeGameModePolicy.Owner, value: GameNativeReceipt, nowMs: Long) =
        sent && preflight != null && preflight.sameReceiverRoute(value) &&
            NativeGameModePolicy.freshZero(expected, value.host, preflight.host.delaySerial, this, nowMs)
}
internal object NativeGameTargetGuard {
    fun preflight(owner: GameControlOwner, route: GameNativeReceipt, serial: Long,
        value: GameNativeReceipt, target: Int, nowMs: Long, keepFlushBaseline: Boolean = false,
        gameTargetMs: Int = NativeGameModePolicy.DEFAULT_TARGET_MS, prefill: Boolean = false): Boolean {
        if (target != gameTargetMs && target != NativeGameModePolicy.RESTORE_TARGET_MS) return false
        val sameLease = serial > 0 && value.serial == serial && value.server == route.server
        val sameRequest = value.requestPeer == owner.peer && value.requestMedia == route.host.mediaGeneration &&
            value.requestEncoder == route.encoderGeneration && value.requestAcl == route.acl
        val samePlayback = value.host.peer == owner.peer && value.host.mediaGeneration == route.host.mediaGeneration
        if (!sameLease || !sameRequest || !samePlayback) return false
        if (nowMs - value.observedMs !in 0..100) return false
        if (target == NativeGameModePolicy.RESTORE_TARGET_MS && !prefill) return true
        val allowed = if (prefill) target == NativeGameModePolicy.RESTORE_TARGET_MS &&
            value.host.reporting && value.host.clockReady && value.routeValid
            else NativeGameModePolicy.canTarget(value.host, target, nowMs)
        return allowed && route.sameReceiverRoute(value) &&
            value.holding && !value.busy && value.hasExpectedFlush(keepFlushBaseline) &&
            value.host.streaming && value.host.encoderReady && !value.host.scoOrMicrophone &&
            value.leaseDeadlineMs > nowMs
    }
    fun finalWrite(owns: Boolean, target: Int, nowMs: Long, observedMs: Long, expectedEpoch: Long,
        currentEpoch: Long, applyAllowed: Boolean, leaseDeadlineMs: Long,
        gameTargetMs: Int = NativeGameModePolicy.DEFAULT_TARGET_MS, prefill: Boolean = false) = owns &&
        nowMs - observedMs in 0..100 && ((!prefill && target == NativeGameModePolicy.RESTORE_TARGET_MS) ||
            (target == (if (prefill) NativeGameModePolicy.RESTORE_TARGET_MS else gameTargetMs) && applyAllowed &&
            expectedEpoch == currentEpoch && nowMs < leaseDeadlineMs))
}
internal interface NativeGameModePorts {
    fun nowMs(): Long
    fun owns(owner: GameControlOwner): Boolean
    suspend fun snapshot(heartbeat: GameNativeHold?): GameNativeReceipt?
    suspend fun prepare(owner: GameControlOwner, route: GameNativeReceipt,
        recovering: NativeGameRestoreRecord? = null): GameNativeReceipt?
    suspend fun target(owner: GameControlOwner, route: GameNativeReceipt, serial: Long, targetMs: Int,
        prefill: Boolean = false): GameTargetWrite
    suspend fun beginClock(serial: Long, owner: GameControlOwner, route: GameNativeReceipt,
        clock: NativeGameModePolicy.Clock, restoring: Boolean): GameNativeReceipt?
    suspend fun cancelClock(hold: GameNativeHold): GameNativeReceipt?
    suspend fun restore(hold: GameNativeHold): GameNativeReceipt?
    suspend fun receiverRestoreRecord(peer: List<Int>): NativeGameRestoreRecord? = null
    suspend fun rememberReceiverWrite(record: NativeGameRestoreRecord, replacing: NativeGameRestoreRecord? = null): Boolean = true
    suspend fun forgetReceiverWrite(record: NativeGameRestoreRecord) {}
    suspend fun restoreReplacedReceiver(owner: GameControlOwner, record: NativeGameRestoreRecord,
        route: GameNativeReceipt): GameTargetWrite =
        GameTargetWrite(false, nowMs(), mayHaveReachedRemote = false)
}

private data class FailedGameAttempt(val control: GameControlOwner, val route: GameNativeReceipt, val targetMs: Int,
    val issue: NativeGameModeController.Issue) {
    fun matches(current: GameControlOwner?, value: GameNativeReceipt?, target: Int) =
        value != null && sameGameControl(control, current) && route.sameReceiverRoute(value) &&
            route.host.startedMs == value.host.startedMs && targetMs == target
}

/** One transition at a time. The Android wrapper supplies only current-session effects. */
internal class NativeGameModeEngine(private val ports: NativeGameModePorts,
    private val keepFlushBaseline: Boolean = false,
    private val defaultTargetMs: Int = NativeGameModePolicy.DEFAULT_TARGET_MS) {
    private var gameTargetMs = defaultTargetMs
    private var selectedMinimumMs = defaultTargetMs
    private enum class Stage { IDLE, HOLD, PREFILL, REFILL_CLOCK, SETTLING, REPORT_ON, CLOCK_ON, ACTIVE, RETARGET,
        REPORT_OFF, CLOCK_OFF, RESTORE, UNRESOLVED }
    private var stage = Stage.IDLE
    private var owner: GameControlOwner? = null
    private var route: GameNativeReceipt? = null
    @Volatile var hold: GameNativeHold? = null; private set
    val holdSerial get() = hold?.serial ?: 0L
    @Volatile var remoteRestorePending = false; private set
    @Volatile var nativeObligation = false; private set
    private var lastControl: GameControlOwner? = null
    private var capabilityKnown = false
    private var available = false
    private var hostSupported = false
    private var targetWrite: GameTargetWrite? = null
    private var phaseDeadline = 0L
    private var transitionDeadline = 0L
    private var clockRequest = 0L
    private var clockBefore = 0L
    private var issue = NativeGameModeController.Issue.NONE
    private var restoreNeedsClock = false
    private var restoreRetryRequested = false
    private var restoreRetriedOnStart = false
    private var pausedActive = false
    private var lastRestoreRoute: GameNativeReceipt? = null
    private var wasBlocked = false
    private var failedAttempt: FailedGameAttempt? = null
    private val failedIssue get() = failedAttempt?.issue
    private val live = LiveGameBuffer(ports)
    private var previousDesired = false
    private var lastReceipt: GameNativeReceipt? = null
    private var journalPeer: List<Int>? = null
    private var journalTarget: NativeGameRestoreRecord? = null
    private val recovery = GameReceiverRecovery(ports)
    // The intent survives a stopped encoder. Measurements and clock requests never do.
    private var normalFirst = false
    private var inheriting: NativeGameRestoreRecord? = null
    private var normalRetried = false
    private var provisional = false

    private fun policyOwner(): NativeGameModePolicy.Owner? = owner?.let { current ->
        route?.let { NativeGameModePolicy.Owner(current.peer, it.host.mediaGeneration, current.session) }
    }
    private fun sameNativeOwner(value: GameNativeReceipt) = value.sameRequest(route, holdSerial)
    private fun verifiedHold(value: GameNativeReceipt) = sameNativeOwner(value) && value.holding &&
        !value.busy && value.baselineKnown && value.hasExpectedFlush(keepFlushBaseline)
    private fun sameAttempt(control: GameControlOwner?, value: GameNativeReceipt?) =
        failedAttempt?.matches(control, value, selectedMinimumMs) == true
    private fun recordFailure(reason: NativeGameModeController.Issue) {
        val captured = owner
        val original = route
        if (captured != null && original != null && failedAttempt == null) {
            failedAttempt = FailedGameAttempt(captured, original, selectedMinimumMs, reason)
        }
        issue = failedIssue ?: reason
    }
    private fun ownsRemote(control: GameControlOwner?, value: GameNativeReceipt?): Boolean {
        val current = owner ?: return false
        val expected = policyOwner() ?: return false
        return sameGameControl(current, control) && ports.owns(current) && value != null && value.server == route?.server &&
            NativeGameModePolicy.canRestore(expected, current.session, value.host)
    }
    private fun state(desired: Boolean): NativeGameModeController.State {
        val value = lastReceipt
        val waiting = desired && waitingForResumedAudio(value)
        return NativeGameModeController.State(desiredOn = desired,
        available = available, active = stage == Stage.ACTIVE || stage == Stage.RETARGET,
        restoring = stage in RESTORING || stage in REBUILDING || recovery.waitingForReport,
        remoteRestorePending = remoteRestorePending,
        issue = if (waiting) NativeGameModeController.Issue.WAITING_FOR_AUDIO else issue, hostSupported = hostSupported,
        shortMotionPublished = available && lastControl != null && value?.shortMotionPublished == true,
        receiverTargetMs = gameTargetMs, receiverReportTenths = value?.host?.delayTenths ?: 0,
        requestedReceiverTargetMs = live.requestedMs ?: gameTargetMs,
        receiverTargetFeedbackPending = stage == Stage.RETARGET,
        adaptiveBufferAvailable = value?.senderGapEndUs != null,
        receiverReportSerial = value?.host?.delaySerial ?: 0, receiverReportAtMs = value?.host?.delayReceivedMs ?: 0)
    }

    private fun waitingForResumedAudio(value: GameNativeReceipt?): Boolean {
        // A paused stream can owe a receiver report after local native work has settled.
        if (!pausedActive || nativeObligation || failedIssue != null) return false
        return stage == Stage.UNRESOLVED && value != null && !value.host.streaming &&
            !value.host.scoOrMicrophone && value.restored && sameNativeOwner(value) &&
            ownsRemote(lastControl, value) && value.acl == route?.acl
    }

    suspend fun tick(desired: Boolean, eligible: Boolean, blocked: Boolean,
        control: GameControlOwner?, requestedTargetMs: Int = defaultTargetMs,
        adaptiveBuffer: Boolean = false): NativeGameModeController.State {
        val becameUnblocked = wasBlocked && !blocked
        wasBlocked = blocked
        if (blocked || !eligible) pausedActive = false
        val continuing = desired && previousDesired
        val minimumChanged = requestedTargetMs != selectedMinimumMs
        val desiredChanged = desired != previousDesired || minimumChanged
        if (desiredChanged) {
            failedAttempt = null; pausedActive = false
            live.resetAdaptation()
        }
        previousDesired = desired
        selectedMinimumMs = requestedTargetMs
        val changed = !sameGameControl(lastControl, control)
        if (changed) {
            lastControl = control; capabilityKnown = false; available = false
            restoreRetryRequested = false; pausedActive = false
        } else if (stage in RESTORING && (becameUnblocked || desiredChanged)) {
            restoreRetryRequested = true
        }
        val previousStream = lastReceipt
        if (!eligible) {
            available = false
            capabilityKnown = false
        }
        if ((eligible && (!capabilityKnown || desired)) || holdSerial > 0 || remoteRestorePending) {
            val renew = if (stage in RENEWING) hold else null
            lastReceipt = ports.snapshot(renew)
            lastReceipt?.let {
                capabilityKnown = eligible; available = eligible && it.supported
                // Retain host capability through a missing route/query; an explicit native reply can revoke it.
                hostSupported = it.supported
            }
        }
        val value = lastReceipt
        // The Off capability poll can be the first observation of this Start, before
        // the saved preference arrives. Only a settled refill consumes that observation.
        val interrupted = (changed && previousStream != null) ||
            (continuing && (blocked || (value != null && route?.sameReceiverRoute(value) == false)))
        normalFirst = normalFirst || value?.needsNormal(previousStream, ports.nowMs(), interrupted) == true
        if (holdWasReplaced(control, value)) {
            // Losing the host lease does not restore the earbuds' per-peer buffer.
            trackReplacement(journalTarget ?: inheriting)
            journalTarget = null
            finishRestore()
        }
        val selectedPeer = control?.peer?.takeIf { eligible && holdSerial == 0L }
        if (selectedPeer != null && journalPeer != selectedPeer) {
            trackReplacement(ports.receiverRestoreRecord(selectedPeer))
            journalPeer = selectedPeer
        }
        // After a real Start the old hold may only release the controller. Transfer
        // its exact debt once local cleanup is complete, before a new 150 ms write.
        if (recovery.routeRetired(value)) trackReplacement(recovery.replacement)
        val waitingForRestore = stage == Stage.RESTORE || stage == Stage.UNRESOLVED
        val previous = journalTarget?.takeIf { waitingForRestore && value != null &&
            nativeRestoreSettled(value) && lastRestoreRoute?.sameReceiverRoute(value) != true }
        val allowed = eligible && !blocked
        val canResume = desired && allowed && !sameAttempt(control, value)
        if (canResume && value != null && control != null) {
            val prior = recovery.inheritance(control, value, previous, normalFirst)
            if (prior != null) {
                normalFirst = true
                if (waitingForRestore) {
                    journalTarget = null
                    finishRestore()
                    trackReplacement(prior)
                }
                gameTargetMs = requestedTargetMs
                if (warm(control, value)) startPrepare(control, value, prior)
                else issue = NativeGameModeController.Issue.WAITING_FOR_AUDIO
                return state(desired)
            }
        }
        if (recovery.replacement != null) {
            issue = NativeGameModeController.Issue.RESTORE_UNCONFIRMED
            if (recovery.reconcile(control, value, allowed, desiredChanged || becameUnblocked))
                return state(desired)
            remoteRestorePending = false
        }
        // A missed poll cannot prove that the local clock is safe for microphone use.
        if (value != null) nativeObligation = holdSerial > 0 && sameNativeOwner(value) &&
            (value.holding || value.busy || value.restorePending || !value.clockNormal)
        val activeHold = stage == Stage.ACTIVE || stage == Stage.RETARGET
        val stoppedActive = activeHold && desired && eligible && !blocked && value != null &&
            !value.host.streaming && !value.host.scoOrMicrophone && sameNativeOwner(value) &&
            ownsRemote(control, value) && value.acl == route?.acl
        if (stoppedActive) pausedActive = true
        val requiresHold = stage in REBUILDING || stage == Stage.REPORT_ON || stage == Stage.CLOCK_ON || activeHold
        if (requiresHold && (value == null || !verifiedHold(value))) {
            // Bluetooth can retire the hold for a call one poll before Android reports it.
            val interruptedHold = stoppedActive || blocked || value?.host?.scoOrMicrophone == true
            if (!interruptedHold && sameGameControl(owner, control))
                recordFailure(NativeGameModeController.Issue.REQUEST_FAILED)
            beginRestore(control, value, forced = true)
        }
        if (stage != Stage.IDLE && stage != Stage.UNRESOLVED && stage !in RESTORING) {
            val settingChanged = !desired || (!activeHold && minimumChanged)
            val sameOwner = sameGameControl(owner, control)
            val routeReady = value != null && route?.sameReceiverRoute(value) == true &&
                value.host.streaming && !value.host.scoOrMicrophone
            val localBlocked = blocked || !eligible || !sameOwner
            val admissionLost = localBlocked || !routeReady
            if (settingChanged || admissionLost || !ports.owns(owner!!))
                beginRestore(control, value, forced = admissionLost)
        }
        if (stage != Stage.IDLE && stage != Stage.ACTIVE && stage != Stage.RETARGET && stage != Stage.UNRESOLVED &&
            ports.nowMs() >= transitionDeadline) {
            if (stage !in RESTORING) {
                recordFailure(NativeGameModeController.Issue.REQUEST_FAILED)
                beginRestore(control, value, forced = true)
            }
            else if (stage == Stage.REPORT_OFF || stage == Stage.CLOCK_OFF) {
                recordFailure(NativeGameModeController.Issue.CLOCK_UNCONFIRMED)
                releaseNative()
            } else unresolved(NativeGameModeController.Issue.RESTORE_UNCONFIRMED)
        }
        val waitingForReport = stage == Stage.RESTORE || stage == Stage.UNRESOLVED
        if (waitingForReport && remoteRestorePending && receivedReport(control, value, restoring = true)) {
            settleReceiverRestore()
        }
        val liveHold = stage == Stage.ACTIVE || stage == Stage.RETARGET || stage == Stage.SETTLING
        val emptyRetarget = stage == Stage.RETARGET && value != null && freshZero(value)
        if (liveHold && value != null && live.needsRepair(value, emptyRetarget)) {
            normalRetried = false
            normalFirst = true
            // Keep the hold's adaptive margin, including a gap on this very poll.
            // A refill can take longer than the sender's one-second observation window.
            live.activeTarget(value, requestedTargetMs, adaptiveBuffer)
            issue = NativeGameModeController.Issue.NONE
            transitionDeadline = ports.nowMs() + 15_000
            sendNormal()
            return state(desired)
        }
        when (stage) {
            Stage.IDLE -> {
                gameTargetMs = requestedTargetMs
                if (!desired) issue = NativeGameModeController.Issue.NONE
                else if (!eligible || !available) issue = NativeGameModeController.Issue.UNSUPPORTED
                else if (blocked) issue = NativeGameModeController.Issue.BUSY
                else if (control == null || value == null || !ports.owns(control))
                    issue = NativeGameModeController.Issue.WAITING_FOR_AUDIO
                else if (sameAttempt(control, value)) issue = failedIssue ?: NativeGameModeController.Issue.REQUEST_FAILED
                else {
                    val expected = NativeGameModePolicy.Owner(control.peer, value.host.mediaGeneration, control.session)
                    if (normalFirst && warm(control, value)) startPrepare(control, value)
                    else if (!NativeGameModePolicy.canApply(expected, control.session, value.host, ports.nowMs(), gameTargetMs))
                        issue = value.waitingIssue(gameTargetMs)
                    else startPrepare(control, value)
                }
            }
            Stage.HOLD -> {
                if (value != null && verifiedHold(value)) {
                    if (value.server != null) {
                        val record = NativeGameRestoreRecord.from(value)
                        if (record == null || !ports.rememberReceiverWrite(record, inheriting)) {
                            recordFailure(NativeGameModeController.Issue.REQUEST_FAILED)
                            beginRestore(control, value, forced = true)
                            return state(desired)
                        }
                        journalTarget = record
                        inheriting = null
                    }
                    if (normalFirst) sendNormal() else sendGameTarget(control, value)
                } else if (value != null && sameNativeOwner(value) && value.phase in setOf(9, 10)) {
                    recordFailure(NativeGameModeController.Issue.REQUEST_FAILED)
                    beginRestore(control, value, forced = true)
                }
            }
            Stage.PREFILL -> observeNormal(value!!)
            Stage.SETTLING -> {
                gameTargetMs = live.activeTarget(value!!, requestedTargetMs, adaptiveBuffer)
                if (ports.nowMs() >= phaseDeadline && NativeGameModePolicy.canTarget(value.host, gameTargetMs, ports.nowMs())) {
                    normalFirst = false
                    sendGameTarget(control, value)
                }
            }
            Stage.REPORT_ON, Stage.REPORT_OFF -> {
                val restoring = stage == Stage.REPORT_OFF
                val fresh = value != null && receivedReport(control, value, restoring)
                val target = if (restoring) NativeGameModePolicy.RESTORE_TARGET_MS else gameTargetMs
                val empty = restoring && !blocked && !restoreRetriedOnStart && value != null &&
                    canRestoreClock(value) && ownsRemote(control, value) && freshZero(value)
                val clock = when {
                    empty -> NativeGameModePolicy.Clock(9, NativeGameModePolicy.RESTORE_TARGET_MS)
                    fresh -> NativeGameModePolicy.clock(value.host.delayTenths, target)
                    else -> null
                }
                val clockDeadline = phaseDeadline + (if (restoring) 0L else CLOCK_START_GRACE_MS)
                if (value != null && clock != null) {
                    // This is timing evidence from the owned receiver. The local clock
                    // adjustment and controller restoration still have to settle separately.
                    if (restoring && fresh) settleReceiverRestore()
                    provisional = empty
                    if (restoring && !canRestoreClock(value)) {
                        releaseNative()
                    } else if (clock.intervalTenths == 10 && clock.driftMs == 0) {
                        if (restoring) releaseNative()
                        else { stage = Stage.ACTIVE; issue = NativeGameModeController.Issue.NONE }
                    } else if (ports.nowMs() > clockDeadline) {
                        recordFailure(NativeGameModeController.Issue.CLOCK_UNCONFIRMED)
                        if (restoring) releaseNative() else beginRestore(control, value, forced = true)
                    } else if (!blocked && value.host.streaming && value.host.encoderReady && !value.host.scoOrMicrophone) {
                        clockBefore = value.clockSerial
                        val result = ports.beginClock(holdSerial, owner!!, route!!, clock, restoring)
                        clockRequest = result?.clockRequest ?: 0
                        if (clockRequest > 0) stage = if (restoring) Stage.CLOCK_OFF else Stage.CLOCK_ON
                        else if (empty) recheckOff(value)
                        else clockFailed(control, value)
                    } else if (restoring) releaseNative()
                } else if (ports.nowMs() >= phaseDeadline) {
                    issue = NativeGameModeController.Issue.REPORT_UNCONFIRMED
                    if (restoring) releaseNative() else {
                        recordFailure(NativeGameModeController.Issue.REPORT_UNCONFIRMED)
                        beginRestore(control, value, forced = true)
                    }
                }
            }
            Stage.CLOCK_ON, Stage.CLOCK_OFF, Stage.REFILL_CLOCK -> {
                val restoring = stage == Stage.CLOCK_OFF
                val canContinue = !blocked && value?.host?.scoOrMicrophone == false && canRestoreClock(value)
                if (restoring && (!canContinue || !ownsRemote(control, value))) {
                    hold?.let { ports.cancelClock(it) }
                    releaseNative()
                } else if (value != null && sameNativeOwner(value) && value.clockRequest == clockRequest &&
                    !value.clockPending) {
                    if (value.clockPhase == 0 && value.clockSerial == 0L) {
                        // Main processed this request but encoder admission refused it; no clock was started.
                        clockFailed(control, value)
                    } else if (value.clockSerial > clockBefore && value.clockEncoder == route!!.encoderGeneration &&
                        value.clockPeer == owner!!.peer) {
                        if (value.clockPhase == 4 && value.clockInterval == 10) {
                            if (stage == Stage.REFILL_CLOCK) finishRefill(value)
                            else if (restoring && provisional) recheckOff(value)
                            else if (restoring) releaseNative()
                            else { stage = Stage.ACTIVE; issue = NativeGameModeController.Issue.NONE }
                        } else if (value.clockPhase in setOf(5, 6)) {
                            clockFailed(control, value)
                        }
                    }
                }
            }
            Stage.ACTIVE -> {
                if (value != null && route?.sameReceiverRoute(value) == true) {
                    val target = live.activeTarget(value, requestedTargetMs, adaptiveBuffer)
                    if (live.shouldSend(target, gameTargetMs, value.host)) sendLiveTarget(target)
                }
            }
            Stage.RETARGET -> {
                if (value != null && route?.sameReceiverRoute(value) == true)
                    live.activeTarget(value, requestedTargetMs, adaptiveBuffer)
                val fresh = receivedReport(control, value, restoring = false)
                // A live adjustment keeps the current controller lease and sender clock.
                if (fresh || ports.nowMs() >= phaseDeadline) {
                    val target = live.finish(fresh)
                    if (fresh) gameTargetMs = target
                    issue = if (fresh) NativeGameModeController.Issue.NONE else NativeGameModeController.Issue.RETARGET_UNCONFIRMED
                    stage = Stage.ACTIVE
                }
            }
            Stage.RESTORE -> {
                if (finishUnchangedPrepare(value)) return state(desired)
                if (nativeRestoreSettled(value) && !remoteRestorePending)
                    finishRestore()
                else if (ports.nowMs() >= phaseDeadline) unresolved(NativeGameModeController.Issue.RESTORE_UNCONFIRMED)
            }
            Stage.UNRESOLVED -> {
                if (finishUnchangedPrepare(value)) return state(desired)
                if (value != null && nativeRestoreSettled(value)) {
                    if (!remoteRestorePending) finishRestore()
                    else if (eligible && !blocked && canResumeRestore(control, value)) {
                        val retryRequested = becameUnblocked || desiredChanged || restoreRetryRequested
                        if (lastRestoreRoute?.sameReceiverRoute(value) != true) {
                            beginRestore(control, value, forced = false)
                        } else if (canRetryCurrentRestore(value, retryRequested)) {
                            restoreRetryRequested = false
                            restoreRetriedOnStart = true
                            writeRestoreTarget(value)
                            stage = Stage.RESTORE
                            transitionDeadline = phaseDeadline
                        }
                    }
                }
            }
        }
        return state(desired)
    }

    private fun warm(control: GameControlOwner, value: GameNativeReceipt) =
        NativeGameModePolicy.warm(NativeGameModePolicy.Owner(control.peer, value.host.mediaGeneration, control.session),
            control.session, value.host, ports.nowMs())

    private suspend fun startPrepare(control: GameControlOwner, value: GameNativeReceipt,
        recovering: NativeGameRestoreRecord? = null) {
        failedAttempt = null
        owner = control; route = value; pausedActive = false; issue = NativeGameModeController.Issue.NONE
        transitionDeadline = ports.nowMs() + 15_000
        val result = ports.prepare(control, value, recovering)
        hold = result?.takeIf { it.server == value.server && it.submittedSerial > 0 }
            ?.let { GameNativeHold(it.submittedSerial, it.server) }
        if (holdSerial > 0) {
            if (recovering != null) {
                trackReplacement(null)
                inheriting = recovering
                remoteRestorePending = true
            }
            normalRetried = false
            live.begin(value)
            stage = Stage.HOLD; nativeObligation = true
        } else {
            // Prepare rereads the journal atomically. Its refusal may mean that an
            // earlier lookup missed a write. Recheck once, keeping the failed-attempt guard.
            if (recovering == null) journalPeer = null
            recordFailure(NativeGameModeController.Issue.REQUEST_FAILED)
            owner = null; route = null
        }
    }

    private suspend fun sendGameTarget(control: GameControlOwner?, value: GameNativeReceipt) {
        // A failed write can still have reached the remote. Own it before attempting IO.
        val pending = remoteRestorePending
        remoteRestorePending = true
        val write = ports.target(owner!!, route!!, holdSerial, gameTargetMs)
        if (!write.sent && !write.mayHaveReachedRemote && !pending) settleReceiverRestore()
        targetWrite = write
        phaseDeadline = write.observedAfterMs + NativeGameModePolicy.REPORT_WINDOW_MS
        if (write.sent) stage = Stage.REPORT_ON
        else {
            recordFailure(NativeGameModeController.Issue.REQUEST_FAILED)
            beginRestore(control, value, forced = true)
        }
    }

    private suspend fun sendNormal() {
        provisional = false
        remoteRestorePending = true
        val write = ports.target(owner!!, route!!, holdSerial, NativeGameModePolicy.RESTORE_TARGET_MS, prefill = true)
        targetWrite = write
        lastRestoreRoute = write.preflight ?: route
        phaseDeadline = write.observedAfterMs + NativeGameModePolicy.REPORT_WINDOW_MS
        if (write.sent) stage = Stage.PREFILL
        else failRefill(NativeGameModeController.Issue.REQUEST_FAILED)
    }

    private suspend fun observeNormal(value: GameNativeReceipt) {
        val now = ports.nowMs()
        val write = checkNotNull(targetWrite)
        val expected = checkNotNull(policyOwner())
        val positive = write.confirmed(expected, value, now, restoring = true)
        // A new zero authorizes one best-effort fill. Silence, a cached zero
        // or a second zero cannot start a clock or authorize the low target.
        provisional = !normalRetried && freshZero(value)
        if ((!positive && !provisional) || now > phaseDeadline + CLOCK_START_GRACE_MS) {
            if (now >= phaseDeadline) retryNormal(NativeGameModeController.Issue.REPORT_UNCONFIRMED)
            return
        }
        val missing = NativeGameModePolicy.RESTORE_TARGET_MS - value.host.delayTenths / 10
        if (missing <= 0) return finishRefill(value)
        clockBefore = value.clockSerial
        clockRequest = ports.beginClock(holdSerial, owner!!, route!!,
            NativeGameModePolicy.Clock(9, missing), restoring = false)?.clockRequest ?: 0
        if (clockRequest > 0) stage = Stage.REFILL_CLOCK
        else retryNormal(NativeGameModeController.Issue.CLOCK_UNCONFIRMED)
    }

    private suspend fun finishRefill(value: GameNativeReceipt) {
        if (provisional) return retryNormal(NativeGameModeController.Issue.REPORT_UNCONFIRMED)
        // A completed refill covers earlier loss. Any new loss while settling
        // belongs to the rebuilt stream, including the last tick before entry.
        live.refilled(value)
        phaseDeadline = ports.nowMs() + NativeGameModePolicy.SETTLE_MS
        stage = Stage.SETTLING
    }

    private suspend fun clockFailed(control: GameControlOwner?, value: GameNativeReceipt) {
        val reason = NativeGameModeController.Issue.CLOCK_UNCONFIRMED
        if (stage == Stage.REFILL_CLOCK) return retryNormal(reason)
        if (stage == Stage.CLOCK_OFF && provisional) return recheckOff(value)
        recordFailure(reason)
        if (stage == Stage.CLOCK_OFF) releaseNative() else beginRestore(control, value, forced = true)
    }

    private fun freshZero(value: GameNativeReceipt): Boolean {
        val write = targetWrite ?: return false
        val now = ports.nowMs()
        return now - write.observedAfterMs in 0 until NativeGameModePolicy.SETTLE_MS &&
            write.explicitZero(policyOwner() ?: return false, value, now)
    }

    private suspend fun recheckOff(value: GameNativeReceipt) {
        provisional = false
        restoreRetriedOnStart = true
        if (writeRestoreTarget(value)) stage = Stage.REPORT_OFF else releaseNative()
    }

    private suspend fun retryNormal(reason: NativeGameModeController.Issue) {
        if (normalRetried) return failRefill(reason)
        normalRetried = true
        sendNormal()
    }

    private suspend fun failRefill(reason: NativeGameModeController.Issue) {
        recordFailure(reason)
        restoreRetriedOnStart = true
        releaseNative()
    }

    private suspend fun sendLiveTarget(target: Int) {
        val write = ports.target(owner!!, route!!, holdSerial, target)
        if (live.sent(target, write)) {
            targetWrite = write
            phaseDeadline = write.observedAfterMs + NativeGameModePolicy.REPORT_WINDOW_MS
            stage = Stage.RETARGET
        } else issue = NativeGameModeController.Issue.RETARGET_UNCONFIRMED
    }

    private fun holdWasReplaced(control: GameControlOwner?, value: GameNativeReceipt?): Boolean {
        val previousServer = hold?.server ?: return false
        val currentServer = value?.server ?: return false
        if (currentServer != previousServer) return true
        val saved = journalTarget ?: inheriting ?: return false
        return (value.nativeIdle && saved.retiredBy(value)) ||
            (!sameGameControl(owner, control) && saved.ready(value))
    }

    private fun receivedReport(control: GameControlOwner?, value: GameNativeReceipt?, restoring: Boolean): Boolean {
        val expected = policyOwner() ?: return false
        return value != null && sameNativeOwner(value) && ownsRemote(control, value) &&
            targetWrite?.confirmed(expected, value, ports.nowMs(), restoring) == true
    }

    private fun nativeRestoreSettled(value: GameNativeReceipt?): Boolean =
        value != null && sameNativeOwner(value) && value.restored && !nativeObligation

    private fun restartOwner(control: GameControlOwner?) =
        available && !wasBlocked && control != null && sameGameControl(lastControl, control) && ports.owns(control)

    // An unanswered receiver write can survive a failed refill. Allow the user
    // to request a real Stop/Start once local cleanup has finished, keeping
    // that write in the journal until the replacement stream is verified.
    fun canRequestRestart(control: GameControlOwner? = lastControl, value: GameNativeReceipt? = lastReceipt): Boolean {
        // With Game Mode off and no cleanup due, the controller gets its own fresh route.
        if (stage == Stage.IDLE && !remoteRestorePending) return true
        if (!restartOwner(control) || value?.sameRestartRoute(lastReceipt) != true) return false
        return when (stage) {
            Stage.IDLE -> hold == null && !nativeObligation && recovery.canRestart(control, value)
            Stage.ACTIVE, Stage.RETARGET -> verifiedHold(value) && route?.sameReceiverRoute(value) == true
            Stage.UNRESOLVED -> nativeRestoreSettled(value) && value.nativeIdle
            else -> false
        }
    }

    private fun canRestoreClock(value: GameNativeReceipt?) =
        value != null && restoreNeedsClock && route?.sameReceiverRoute(value) == true && verifiedHold(value)

    private fun canResumeRestore(control: GameControlOwner?, value: GameNativeReceipt) =
        ownsRemote(control, value) && value.host.streaming && value.host.encoderReady &&
            value.host.reporting && !value.host.scoOrMicrophone && journalTarget?.ready(value) != false

    private fun canRetryCurrentRestore(value: GameNativeReceipt, admissionChanged: Boolean): Boolean {
        val write = targetWrite ?: return admissionChanged && !restoreRetriedOnStart
        // Settings work can briefly block audio too. Only a local refusal leaves a spent
        // retry safe to repeat on the same stream when admission opens again.
        if (restoreRetriedOnStart) return admissionChanged && !write.mayHaveReachedRemote
        if (!admissionChanged && (!value.routeValid || value.host.startedMs <= 0)) return false
        return !write.mayHaveReachedRemote ||
            ports.nowMs() - write.observedAfterMs > NativeGameModePolicy.REPORT_WINDOW_MS
    }

    private suspend fun settleReceiverRestore() {
        (journalTarget ?: inheriting)?.let { ports.forgetReceiverWrite(it) }
        journalTarget = null
        inheriting = null
        remoteRestorePending = false
    }

    private fun trackReplacement(record: NativeGameRestoreRecord?) {
        recovery.track(record)
        remoteRestorePending = record != null
    }

    private fun pendingNormalOn(value: GameNativeReceipt?): Boolean {
        val normalInFlight = stage == Stage.PREFILL || stage == Stage.REPORT_OFF || stage == Stage.CLOCK_OFF
        return normalInFlight && value != null && targetWrite?.preflight?.sameReceiverRoute(value) == true
    }

    private fun startRestoreWindow(value: GameNativeReceipt?, forced: Boolean) {
        provisional = false
        restoreRetryRequested = false
        transitionDeadline = ports.nowMs() + if (forced) 3000 else 15_000
        if (value == null || lastRestoreRoute?.sameReceiverRoute(value) != true) restoreRetriedOnStart = false
        lastRestoreRoute = value
        restoreNeedsClock = !forced && value?.holding == true
    }

    private suspend fun beginRestore(control: GameControlOwner?, value: GameNativeReceipt?, forced: Boolean) {
        if (finishUnchangedPrepare(value)) return
        startRestoreWindow(value, forced)
        issue = if (ownsRemote(control, value)) issue else NativeGameModeController.Issue.OWNER_LOST
        hold?.let { ports.cancelClock(it) }
        // A microphone interruption can race a pending prefill or Off request.
        // Release the clock without invalidating the reply to that same 150 ms write.
        if (forced && pendingNormalOn(value)) return releaseNative()
        targetWrite = null
        val rebuild = previousDesired && normalFirst && value?.succeeds(journalTarget, route) == true
        if (forced && rebuild) {
            lastRestoreRoute = route
            return releaseNative()
        }
        if (remoteRestorePending && ownsRemote(control, value)) {
            if (writeRestoreTarget(value!!) && !forced) { stage = Stage.REPORT_OFF; return }
        }
        releaseNative()
    }

    private suspend fun writeRestoreTarget(value: GameNativeReceipt): Boolean {
        val write = ports.target(owner!!, route!!, holdSerial, NativeGameModePolicy.RESTORE_TARGET_MS)
        targetWrite = write
        lastRestoreRoute = write.preflight ?: value
        phaseDeadline = write.observedAfterMs + NativeGameModePolicy.REPORT_WINDOW_MS
        return write.sent
    }

    private suspend fun releaseNative() {
        hold?.let { ports.restore(it) }
        stage = Stage.RESTORE
        phaseDeadline = ports.nowMs() + 2500
    }

    private fun unresolved(reason: NativeGameModeController.Issue) {
        stage = Stage.UNRESOLVED
        issue = failedIssue ?: reason
    }

    private fun finishUnchangedPrepare(value: GameNativeReceipt?): Boolean {
        if (remoteRestorePending && inheriting == null) return false
        if (holdSerial <= 0 || value == null) return false
        if (!sameNativeOwner(value) || !value.noControllerMutation) return false
        // This exact Prepare never touched the controller; there is no readback to restore.
        if (!wasBlocked && !value.host.scoOrMicrophone) recordFailure(NativeGameModeController.Issue.REQUEST_FAILED)
        finishRestore()
        return true
    }

    private fun finishRestore() {
        inheriting?.let { trackReplacement(it) }
        inheriting = null
        restoreRetryRequested = false; pausedActive = false
        restoreRetriedOnStart = false
        lastRestoreRoute = null; targetWrite = null
        live.reset()
        hold = null; nativeObligation = false
        stage = Stage.IDLE; owner = null; route = null
        issue = failedIssue ?: NativeGameModeController.Issue.NONE
    }

    suspend fun shutdown(control: GameControlOwner?, expectedHold: GameNativeHold? = null) {
        val current = hold ?: return
        // A microphone cleanup can run after a full release and a new Prepare.
        if (expectedHold != null && current !== expectedHold) return
        // A brief microphone session may end between polls. Its forced restore
        // cannot run a refill clock, even when the receiver replies immediately.
        normalFirst = true
        if (stage == Stage.RESTORE || stage == Stage.UNRESOLVED) return // Release already submitted.
        beginRestore(control, lastReceipt, forced = true)
    }

    private companion object {
        const val CLOCK_START_GRACE_MS = 500L
        val REBUILDING = setOf(Stage.PREFILL, Stage.REFILL_CLOCK, Stage.SETTLING)
        val RESTORING = setOf(Stage.REPORT_OFF, Stage.CLOCK_OFF, Stage.RESTORE)
        val RENEWING = setOf(Stage.HOLD, Stage.REPORT_ON, Stage.CLOCK_ON, Stage.ACTIVE, Stage.RETARGET,
            Stage.REPORT_OFF, Stage.CLOCK_OFF) + REBUILDING
    }
}
