/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.utils

internal data class GameControlOwner(val peer: List<Int>, val session: Long, val socket: Any)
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
) {
    val restored get() = !busy && !holding && !restorePending && !clockPending && clockInterval == 10 &&
        baselineKnown && currentKnown && baseline == current
    fun hasExpectedFlush(legacyKeepBaseline: Boolean) = currentKnown &&
        if (keepFlushBaseline ?: legacyKeepBaseline) baselineKnown && current == baseline else current == 96
    val nativeIdle get() = !busy && !holding && !restorePending && !clockPending && clockSettled
    fun sameReceiverRoute(other: GameNativeReceipt) = server == other.server && host.peer == other.host.peer &&
        host.mediaGeneration == other.host.mediaGeneration && encoderGeneration == other.encoderGeneration &&
        acl == other.acl && mediaCid == other.mediaCid && startedNs == other.startedNs
}
internal data class GameTargetWrite(val sent: Boolean, val observedAfterMs: Long,
    val observedAfterNs: Long = observedAfterMs * 1_000_000, val mayHaveReachedRemote: Boolean = true)
internal object NativeGameTargetGuard {
    fun preflight(owner: GameControlOwner, route: GameNativeReceipt, serial: Long,
        value: GameNativeReceipt, target: Int, nowMs: Long, keepFlushBaseline: Boolean = false,
        gameTargetMs: Int = NativeGameModePolicy.DEFAULT_TARGET_MS): Boolean {
        if (target != gameTargetMs && target != NativeGameModePolicy.RESTORE_TARGET_MS) return false
        val sameLease = serial > 0 && value.serial == serial && value.server == route.server
        val sameRequest = value.requestPeer == owner.peer && value.requestMedia == route.host.mediaGeneration &&
            value.requestEncoder == route.encoderGeneration && value.requestAcl == route.acl
        val samePlayback = value.host.peer == owner.peer && value.host.mediaGeneration == route.host.mediaGeneration
        if (!sameLease || !sameRequest || !samePlayback) return false
        if (nowMs - value.observedMs !in 0..100) return false
        return target == NativeGameModePolicy.RESTORE_TARGET_MS ||
            (NativeGameModePolicy.canTarget(value.host, target, nowMs) &&
            value.holding && !value.busy && value.hasExpectedFlush(keepFlushBaseline) &&
            value.host.streaming && value.host.encoderReady && !value.host.scoOrMicrophone &&
            value.encoderGeneration == route.encoderGeneration && value.acl == route.acl &&
            value.leaseDeadlineMs > nowMs)
    }
    fun finalWrite(owns: Boolean, target: Int, nowMs: Long, observedMs: Long, expectedEpoch: Long,
        currentEpoch: Long, applyAllowed: Boolean, leaseDeadlineMs: Long,
        gameTargetMs: Int = NativeGameModePolicy.DEFAULT_TARGET_MS) = owns &&
        nowMs - observedMs in 0..100 && (target == NativeGameModePolicy.RESTORE_TARGET_MS ||
            (target == gameTargetMs && applyAllowed &&
            expectedEpoch == currentEpoch && nowMs < leaseDeadlineMs))
}
internal interface NativeGameModePorts {
    fun nowMs(): Long
    fun owns(owner: GameControlOwner): Boolean
    suspend fun snapshot(heartbeat: GameNativeHold?): GameNativeReceipt?
    suspend fun prepare(owner: GameControlOwner, route: GameNativeReceipt): GameNativeReceipt?
    suspend fun target(owner: GameControlOwner, route: GameNativeReceipt, serial: Long, targetMs: Int): GameTargetWrite
    suspend fun beginClock(serial: Long, owner: GameControlOwner, route: GameNativeReceipt,
        clock: NativeGameModePolicy.Clock, restoring: Boolean): GameNativeReceipt?
    suspend fun cancelClock(hold: GameNativeHold): GameNativeReceipt?
    suspend fun restore(hold: GameNativeHold): GameNativeReceipt?
    suspend fun receiverRestoreRecord(peer: List<Int>): NativeGameRestoreRecord? = null
    suspend fun rememberReceiverWrite(record: NativeGameRestoreRecord): Boolean = true
    suspend fun forgetReceiverWrite(record: NativeGameRestoreRecord) {}
    suspend fun restoreReplacedReceiver(owner: GameControlOwner, record: NativeGameRestoreRecord,
        route: GameNativeReceipt): GameTargetWrite =
        GameTargetWrite(false, nowMs(), mayHaveReachedRemote = false)
}

/** One transition at a time. The Android wrapper supplies only current-session effects. */
internal class NativeGameModeEngine(private val ports: NativeGameModePorts,
    private val keepFlushBaseline: Boolean = false,
    private val defaultTargetMs: Int = NativeGameModePolicy.DEFAULT_TARGET_MS) {
    private var gameTargetMs = defaultTargetMs
    private var previousTargetMs = defaultTargetMs
    private enum class Stage { IDLE, HOLD, REPORT_ON, CLOCK_ON, ACTIVE, RETARGET, REPORT_OFF, CLOCK_OFF, RESTORE, UNRESOLVED }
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
    private var beforeReport = 0L
    private var sentAt = 0L
    private var sentAtNs = 0L
    private var phaseDeadline = 0L
    private var transitionDeadline = 0L
    private var clockRequest = 0L
    private var clockBefore = 0L
    private var issue = NativeGameModeController.Issue.NONE
    private var restoreWriteMayHaveReachedRemote = false
    private var restoreNeedsClock = false
    private var restoreRetryRequested = false
    private var restoreRetriedOnStart = false
    private var pausedActive = false
    private var lastRestoreStart = Long.MIN_VALUE
    private var wasBlocked = false
    private data class Attempt(val control: GameControlOwner, val server: String?, val media: Long,
        val encoder: Long, val start: Long, val targetMs: Int)
    private var failedAttempt: Attempt? = null
    private var failedIssue: NativeGameModeController.Issue? = null
    private var pendingTargetMs: Int? = null
    private var failedTargetMs: Int? = null
    private var liveTargetRetried = false
    private var liveTargetRetryAtMs = 0L
    private var automaticTargetMs: Int? = null
    private var lastSenderGapUs = 0L
    private var lastBufferAdjustmentMs = 0L
    private var previousDesired = false
    private var lastReceipt: GameNativeReceipt? = null
    private var journalPeer: List<Int>? = null
    private var journalTarget: NativeGameRestoreRecord? = null
    private var replacement: NativeGameRestoreRecord? = null
    private var replacementOwner: GameControlOwner? = null
    private var replacementWrite: GameTargetWrite? = null
    private var replacementRoute: GameNativeReceipt? = null
    private var replacementRetried = false

    private fun sameControl(a: GameControlOwner?, b: GameControlOwner?): Boolean {
        if (a == null || b == null) return a == null && b == null
        return a.socket === b.socket && a.session == b.session && a.peer == b.peer
    }
    private fun policyOwner(): NativeGameModePolicy.Owner? = owner?.let { current ->
        route?.let { NativeGameModePolicy.Owner(current.peer, it.host.mediaGeneration, current.session) }
    }
    private fun sameRoute(value: GameNativeReceipt): Boolean {
        val original = route ?: return false
        return value.server == original.server && value.host.peer == original.host.peer &&
            value.host.mediaGeneration == original.host.mediaGeneration &&
            value.encoderGeneration == original.encoderGeneration && value.acl == original.acl
    }
    private fun sameNativeOwner(value: GameNativeReceipt): Boolean {
        val original = route ?: return false
        return value.server == original.server && value.serial == holdSerial && value.requestPeer == original.host.peer &&
            value.requestMedia == original.host.mediaGeneration && value.requestEncoder == original.encoderGeneration &&
            value.requestAcl == original.acl
    }
    private fun verifiedHold(value: GameNativeReceipt) = sameNativeOwner(value) && value.holding &&
        !value.busy && value.baselineKnown && value.hasExpectedFlush(keepFlushBaseline)
    private fun sameAttempt(control: GameControlOwner?, value: GameNativeReceipt?): Boolean {
        val failed = failedAttempt ?: return false
        return value != null && sameControl(failed.control, control) && failed.server == value.server &&
            failed.media == value.host.mediaGeneration &&
            failed.encoder == value.encoderGeneration && failed.start == value.host.startedMs &&
            failed.targetMs == gameTargetMs
    }
    private fun recordFailure(reason: NativeGameModeController.Issue) {
        val captured = owner
        val original = route
        if (captured != null && original != null && failedAttempt == null) {
            failedAttempt = Attempt(captured, original.server, original.host.mediaGeneration, original.encoderGeneration,
                original.host.startedMs, gameTargetMs)
            failedIssue = reason
        }
        issue = failedIssue ?: reason
    }
    private fun ownsRemote(control: GameControlOwner?, value: GameNativeReceipt?): Boolean {
        val current = owner ?: return false
        val expected = policyOwner() ?: return false
        return sameControl(current, control) && ports.owns(current) && value != null && value.server == route?.server &&
            NativeGameModePolicy.canRestore(expected, current.session, value.host)
    }
    private fun state(desired: Boolean): NativeGameModeController.State {
        val value = lastReceipt
        val waiting = desired && waitingForResumedAudio(value)
        return NativeGameModeController.State(desiredOn = desired,
        available = available, active = stage == Stage.ACTIVE || stage == Stage.RETARGET,
        restoring = stage in RESTORING || replacementWrite?.let { it.mayHaveReachedRemote &&
            ports.nowMs() - it.observedAfterMs in 0..NativeGameModePolicy.REPORT_WINDOW_MS } == true,
        remoteRestorePending = remoteRestorePending,
        issue = if (waiting) NativeGameModeController.Issue.WAITING_FOR_AUDIO else issue, hostSupported = hostSupported,
        shortMotionPublished = available && lastControl != null && value?.shortMotionPublished == true,
        receiverTargetMs = gameTargetMs, receiverReportTenths = value?.host?.delayTenths ?: 0,
        requestedReceiverTargetMs = pendingTargetMs ?: failedTargetMs ?: gameTargetMs,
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
        val desiredChanged = desired != previousDesired || requestedTargetMs != previousTargetMs
        if (desiredChanged) {
            failedAttempt = null; failedIssue = null; pausedActive = false
            automaticTargetMs = null
        }
        previousDesired = desired
        previousTargetMs = requestedTargetMs
        val changed = !sameControl(lastControl, control)
        if (changed) {
            lastControl = control; capabilityKnown = false; available = false
            restoreRetryRequested = false; pausedActive = false
        } else if (stage in RESTORING && (becameUnblocked || desiredChanged)) {
            restoreRetryRequested = true
        }
        if (!eligible) available = false
        if ((eligible && (!capabilityKnown || desired)) || holdSerial > 0 || remoteRestorePending) {
            val renew = if (stage in RENEWING) hold else null
            lastReceipt = ports.snapshot(renew)
            lastReceipt?.let {
                capabilityKnown = true; available = eligible && it.supported
                // Retain host capability through a missing route/query; an explicit native reply can revoke it.
                hostSupported = it.supported
            }
        }
        val value = lastReceipt
        if (holdWasReplaced(control, value)) {
            // Losing the host lease does not restore the earbuds' per-peer buffer.
            trackReplacement(journalTarget)
            journalTarget = null
            finishRestore()
        }
        val selectedPeer = control?.peer?.takeIf { eligible && holdSerial == 0L }
        if (selectedPeer != null && journalPeer != selectedPeer) {
            trackReplacement(ports.receiverRestoreRecord(selectedPeer))
            journalPeer = selectedPeer
        }
        if (reconcileReplacement(control, value, eligible && !blocked, desiredChanged || becameUnblocked))
            return state(desired)
        nativeObligation = value != null && holdSerial > 0 && sameNativeOwner(value) &&
            (value.holding || value.busy || value.restorePending || value.clockPending || value.clockPhase in 2..3)
        val activeHold = stage == Stage.ACTIVE || stage == Stage.RETARGET
        val stoppedActive = activeHold && desired && eligible && !blocked && value != null &&
            !value.host.streaming && !value.host.scoOrMicrophone && sameNativeOwner(value) &&
            ownsRemote(control, value) && value.acl == route?.acl
        if (stoppedActive) pausedActive = true
        if ((stage == Stage.REPORT_ON || stage == Stage.CLOCK_ON || activeHold) &&
            (value == null || !verifiedHold(value))) {
            if (!stoppedActive) recordFailure(NativeGameModeController.Issue.REQUEST_FAILED)
            beginRestore(control, value, forced = true)
        }
        if (stage != Stage.IDLE && stage != Stage.UNRESOLVED && stage !in RESTORING) {
            val settingChanged = !desired || (!activeHold && requestedTargetMs != gameTargetMs)
            val sameOwner = sameControl(owner, control)
            val routeReady = value != null && sameRoute(value) && value.host.streaming && !value.host.scoOrMicrophone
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
        val waitingForRestore = stage == Stage.RESTORE || stage == Stage.UNRESOLVED
        val restoreSent = remoteRestorePending && restoreWriteMayHaveReachedRemote
        if (waitingForRestore && restoreSent && receivedRestoreReport(control, value)) {
            settleReceiverRestore()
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
                    failedAttempt = null; failedIssue = null
                    val expected = NativeGameModePolicy.Owner(control.peer, value.host.mediaGeneration, control.session)
                    if (!NativeGameModePolicy.canApply(expected, control.session, value.host, ports.nowMs(), gameTargetMs))
                        issue = when {
                            !value.host.streaming -> NativeGameModeController.Issue.WAITING_FOR_AUDIO
                            value.host.delayTenths !in 1..65534 -> NativeGameModeController.Issue.WAITING_FOR_TIMING
                            value.host.delayTenths < gameTargetMs * 10 -> NativeGameModeController.Issue.WAITING_FOR_TIMING
                            else -> NativeGameModeController.Issue.WAITING_FOR_AUDIO
                        }
                    else {
                        owner = control; route = value; pausedActive = false; issue = NativeGameModeController.Issue.NONE
                        transitionDeadline = ports.nowMs() + 15_000
                        val result = ports.prepare(control, value)
                        hold = result?.takeIf { it.server == value.server && it.submittedSerial > 0 }
                            ?.let { GameNativeHold(it.submittedSerial, it.server) }
                        if (holdSerial > 0) { stage = Stage.HOLD; nativeObligation = true }
                        else {
                            recordFailure(NativeGameModeController.Issue.REQUEST_FAILED)
                            owner = null; route = null
                        }
                    }
                }
            }
            Stage.HOLD -> {
                if (value != null && verifiedHold(value)) {
                    if (value.server != null) {
                        val record = NativeGameRestoreRecord.from(value)
                        if (record == null || !ports.rememberReceiverWrite(record)) {
                            recordFailure(NativeGameModeController.Issue.REQUEST_FAILED)
                            beginRestore(control, value, forced = true)
                            return state(desired)
                        }
                        journalTarget = record
                    }
                    beforeReport = value.host.delaySerial
                    // A failed write can still have reached the remote; cleanup owns it before attempting IO.
                    val wasRemoteRestorePending = remoteRestorePending
                    remoteRestorePending = true
                    val write = ports.target(owner!!, route!!, holdSerial, gameTargetMs)
                    if (!write.sent && !write.mayHaveReachedRemote && !wasRemoteRestorePending) settleReceiverRestore()
                    sentAt = write.observedAfterMs
                    sentAtNs = write.observedAfterNs
                    phaseDeadline = sentAt + NativeGameModePolicy.REPORT_WINDOW_MS
                    if (write.sent) stage = Stage.REPORT_ON
                    else {
                        recordFailure(NativeGameModeController.Issue.REQUEST_FAILED)
                        beginRestore(control, value, forced = true)
                    }
                } else if (value != null && sameNativeOwner(value) && value.phase in setOf(9, 10)) {
                    recordFailure(NativeGameModeController.Issue.REQUEST_FAILED)
                    beginRestore(control, value, forced = true)
                }
            }
            Stage.REPORT_ON, Stage.REPORT_OFF -> {
                val restoring = stage == Stage.REPORT_OFF
                val expected = policyOwner()
                val fresh = expected != null && value != null && ownsRemote(control, value) &&
                    if (restoring) NativeGameModePolicy.freshRestoreReport(expected, owner!!.session,
                        value.host, beforeReport, sentAt, ports.nowMs(), sentAtNs)
                    else NativeGameModePolicy.freshReport(expected, owner!!.session, value.host,
                        beforeReport, sentAt, ports.nowMs(), sentAtNs)
                val target = if (restoring) NativeGameModePolicy.RESTORE_TARGET_MS else gameTargetMs
                val clock = if (fresh) NativeGameModePolicy.clock(value.host.delayTenths, target) else null
                val clockDeadline = phaseDeadline + (if (restoring) 0L else CLOCK_START_GRACE_MS)
                if (fresh && clock != null) {
                    // This is timing evidence from the owned receiver. The local clock
                    // adjustment and controller restoration still have to settle separately.
                    if (restoring) settleReceiverRestore()
                    if (restoring && !restoreNeedsClock) {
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
                        else {
                            recordFailure(NativeGameModeController.Issue.CLOCK_UNCONFIRMED)
                            if (restoring) releaseNative() else beginRestore(control, value, forced = true)
                        }
                    } else if (restoring) releaseNative()
                } else if (ports.nowMs() >= phaseDeadline) {
                    issue = NativeGameModeController.Issue.REPORT_UNCONFIRMED
                    if (restoring) releaseNative() else {
                        recordFailure(NativeGameModeController.Issue.REPORT_UNCONFIRMED)
                        beginRestore(control, value, forced = true)
                    }
                }
            }
            Stage.CLOCK_ON, Stage.CLOCK_OFF -> {
                val restoring = stage == Stage.CLOCK_OFF
                if (value != null && sameNativeOwner(value) && value.clockRequest == clockRequest &&
                    !value.clockPending) {
                    if (value.clockPhase == 0 && value.clockSerial == 0L) {
                        // Main processed this request but encoder admission refused it; no clock was started.
                        recordFailure(NativeGameModeController.Issue.CLOCK_UNCONFIRMED)
                        if (restoring) releaseNative() else {
                            beginRestore(control, value, forced = true)
                        }
                    } else if (value.clockSerial > clockBefore && value.clockEncoder == route!!.encoderGeneration &&
                        value.clockPeer == owner!!.peer) {
                        if (value.clockPhase == 4 && value.clockInterval == 10) {
                            if (restoring) releaseNative()
                            else { stage = Stage.ACTIVE; issue = NativeGameModeController.Issue.NONE }
                        } else if (value.clockPhase in setOf(5, 6)) {
                            recordFailure(NativeGameModeController.Issue.CLOCK_UNCONFIRMED)
                            if (restoring) releaseNative() else beginRestore(control, value, forced = true)
                        }
                    }
                }
            }
            Stage.ACTIVE -> {
                if (value != null && route?.sameReceiverRoute(value) == true) {
                    val target = activeTarget(value, requestedTargetMs, adaptiveBuffer)
                    val retryAllowed = target != failedTargetMs || (!liveTargetRetried && ports.nowMs() >= liveTargetRetryAtMs)
                    if (retryAllowed && (target != gameTargetMs || failedTargetMs != null) &&
                        NativeGameModePolicy.canTarget(value.host, target, ports.nowMs())) sendLiveTarget(value, target)
                }
            }
            Stage.RETARGET -> {
                val target = checkNotNull(pendingTargetMs)
                if (value != null && route?.sameReceiverRoute(value) == true)
                    activeTarget(value, requestedTargetMs, adaptiveBuffer)
                val fresh = value != null && route?.sameReceiverRoute(value) == true && ownsRemote(control, value) &&
                    NativeGameModePolicy.freshReport(policyOwner()!!, owner!!.session, value.host,
                        beforeReport, sentAt, ports.nowMs(), sentAtNs)
                // A live adjustment keeps the current controller lease and sender clock.
                if (fresh || ports.nowMs() >= phaseDeadline) {
                    if (fresh) gameTargetMs = target
                    failedTargetMs = if (fresh) null else target
                    liveTargetRetryAtMs = ports.nowMs() + LIVE_TARGET_RETRY_DELAY_MS
                    issue = if (fresh) NativeGameModeController.Issue.NONE else NativeGameModeController.Issue.RETARGET_UNCONFIRMED
                    pendingTargetMs = null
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
                    else if (!blocked && ownsRemote(control, value) && value.host.streaming) {
                        if (value.host.startedMs != lastRestoreStart || becameUnblocked || desiredChanged || restoreRetryRequested) {
                            beginRestore(control, value, forced = false)
                        } else if (eligible && canRetryCurrentRestore(value)) {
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

    private fun activeTarget(value: GameNativeReceipt, minimum: Int, adaptive: Boolean): Int {
        val gapEndUs = value.senderGapEndUs
        if (!adaptive || gapEndUs == null) {
            automaticTargetMs = null
            return minimum
        }
        val now = ports.nowMs()
        val priorTarget = automaticTargetMs
        var target = priorTarget ?: minimum
        if (priorTarget == null) lastBufferAdjustmentMs = now
        if (gapEndUs > lastSenderGapUs && gapEndUs > value.startedNs / 1_000 &&
            now - gapEndUs / 1_000 in 0..1_000) {
            lastSenderGapUs = gapEndUs
            val lowerStep = (target - 5).coerceAtLeast(minimum)
            if (value.senderGapUs >= lowerStep * 1_000L) lastBufferAdjustmentMs = now
            if (value.senderGapUs >= target * 1_000L) {
                val gapMs = ((value.senderGapUs.coerceAtMost(60_000) + 999) / 1_000).toInt()
                target = maxOf(target + 10, gapMs + 5).coerceAtMost(NativeGameModePolicy.TARGET_RANGE_MS.last)
            }
        }
        if (target > minimum && now - lastBufferAdjustmentMs >= 60_000) {
            target = (target - 5).coerceAtLeast(minimum)
            lastBufferAdjustmentMs = now
        }
        automaticTargetMs = target
        return target
    }

    private suspend fun sendLiveTarget(value: GameNativeReceipt, target: Int) {
        liveTargetRetried = target == failedTargetMs
        beforeReport = value.host.delaySerial
        val write = ports.target(owner!!, route!!, holdSerial, target)
        if (write.sent || write.mayHaveReachedRemote) {
            pendingTargetMs = target
            sentAt = write.observedAfterMs
            sentAtNs = write.observedAfterNs
            phaseDeadline = sentAt + NativeGameModePolicy.REPORT_WINDOW_MS
            stage = Stage.RETARGET
        } else {
            failedTargetMs = target
            liveTargetRetryAtMs = ports.nowMs() + LIVE_TARGET_RETRY_DELAY_MS
            issue = NativeGameModeController.Issue.RETARGET_UNCONFIRMED
        }
    }

    private fun holdWasReplaced(control: GameControlOwner?, value: GameNativeReceipt?): Boolean {
        val previousServer = hold?.server ?: return false
        val currentServer = value?.server ?: return false
        if (currentServer != previousServer) return true
        val saved = journalTarget ?: return false
        return (value.nativeIdle && saved.retiredBy(value)) ||
            (!sameControl(owner, control) && saved.ready(value))
    }

    private fun receivedRestoreReport(control: GameControlOwner?, value: GameNativeReceipt?): Boolean {
        val expected = policyOwner() ?: return false
        return value != null && ownsRemote(control, value) &&
            NativeGameModePolicy.freshRestoreReport(expected, expected.controlSession, value.host,
                beforeReport, sentAt, ports.nowMs(), sentAtNs)
    }

    private fun nativeRestoreSettled(value: GameNativeReceipt?): Boolean =
        value != null && sameNativeOwner(value) && value.restored && !nativeObligation

    private fun canRetryCurrentRestore(value: GameNativeReceipt): Boolean = !restoreRetriedOnStart &&
        value.routeValid && value.host.startedMs > 0 && value.host.reporting && value.host.encoderReady &&
        !value.host.scoOrMicrophone && sameRoute(value) &&
        value.mediaCid == route?.mediaCid && (!restoreWriteMayHaveReachedRemote ||
            ports.nowMs() - sentAt > NativeGameModePolicy.REPORT_WINDOW_MS)

    private suspend fun settleReceiverRestore() {
        journalTarget?.let { ports.forgetReceiverWrite(it) }
        journalTarget = null
        remoteRestorePending = false
    }

    private fun trackReplacement(record: NativeGameRestoreRecord?) {
        replacement = record
        replacementOwner = null
        replacementWrite = null
        replacementRoute = null
        replacementRetried = false
        remoteRestorePending = record != null
    }

    private suspend fun reconcileReplacement(control: GameControlOwner?, value: GameNativeReceipt?,
        allowed: Boolean, retryWithoutWire: Boolean): Boolean {
        val record = replacement ?: return false
        issue = NativeGameModeController.Issue.RESTORE_UNCONFIRMED
        val ownerChanged = control != null && !sameControl(control, replacementOwner)
        val retryRefusedWrite = replacementWrite?.mayHaveReachedRemote == false && (retryWithoutWire || ownerChanged)
        if (replacementRouteRetired(value) || retryRefusedWrite) trackReplacement(record)

        if (value == null || control?.peer != record.peer || !ports.owns(control)) return true
        if (!record.canRestoreReceiver(value)) return true
        if (replacementConfirmed(control, value)) {
            ports.forgetReceiverWrite(record)
            trackReplacement(null)
            return false
        }
        if (allowed) sendReplacementRestore(control, record, value)
        return true
    }

    private fun replacementRouteRetired(value: GameNativeReceipt?): Boolean {
        val attempted = replacementRoute ?: return false
        if (attempted.server == null || value?.server == null) return false
        if (value.server != attempted.server) return true
        if (!value.routeValid) return false
        return value.host.mediaGeneration > attempted.host.mediaGeneration ||
            (value.host.mediaGeneration == attempted.host.mediaGeneration && value.startedNs > attempted.startedNs)
    }

    private fun replacementConfirmed(control: GameControlOwner, value: GameNativeReceipt): Boolean {
        val write = replacementWrite ?: return false
        if (!write.mayHaveReachedRemote || !sameControl(control, replacementOwner) ||
            replacementRoute?.sameReceiverRoute(value) != true) return false
        val expected = NativeGameModePolicy.Owner(control.peer, value.host.mediaGeneration, control.session)
        return NativeGameModePolicy.freshRestoreReport(expected, control.session, value.host, beforeReport,
            write.observedAfterMs, ports.nowMs(), write.observedAfterNs)
    }

    private suspend fun sendReplacementRestore(control: GameControlOwner, record: NativeGameRestoreRecord,
        value: GameNativeReceipt) {
        val write = replacementWrite
        val retry = write?.mayHaveReachedRemote == true && !replacementRetried &&
            sameControl(control, replacementOwner) && replacementRoute?.sameReceiverRoute(value) == true &&
            ports.nowMs() - write.observedAfterMs > NativeGameModePolicy.REPORT_WINDOW_MS
        if (write != null && !retry) return
        if (retry) replacementRetried = true
        val result = ports.restoreReplacedReceiver(control, record, value)
        if (retry && !result.mayHaveReachedRemote) return
        beforeReport = value.host.delaySerial
        replacementOwner = control
        replacementRoute = value
        replacementWrite = result
    }

    private suspend fun beginRestore(control: GameControlOwner?, value: GameNativeReceipt?, forced: Boolean) {
        if (finishUnchangedPrepare(value)) return
        restoreRetryRequested = false
        transitionDeadline = ports.nowMs() + if (forced) 3000 else 15_000
        val playbackStart = value?.host?.startedMs ?: Long.MIN_VALUE
        if (playbackStart != lastRestoreStart) restoreRetriedOnStart = false
        lastRestoreStart = playbackStart
        restoreNeedsClock = !forced && value?.holding == true
        issue = if (ownsRemote(control, value)) issue else NativeGameModeController.Issue.OWNER_LOST
        hold?.let { ports.cancelClock(it) }
        restoreWriteMayHaveReachedRemote = false
        if (remoteRestorePending && ownsRemote(control, value)) {
            if (writeRestoreTarget(value!!) && !forced) { stage = Stage.REPORT_OFF; return }
        }
        releaseNative()
    }

    private suspend fun writeRestoreTarget(value: GameNativeReceipt): Boolean {
        beforeReport = value.host.delaySerial
        restoreWriteMayHaveReachedRemote = true
        val write = ports.target(owner!!, route!!, holdSerial, NativeGameModePolicy.RESTORE_TARGET_MS)
        restoreWriteMayHaveReachedRemote = write.sent || write.mayHaveReachedRemote
        sentAt = write.observedAfterMs
        sentAtNs = write.observedAfterNs
        phaseDeadline = sentAt + NativeGameModePolicy.REPORT_WINDOW_MS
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
        if (remoteRestorePending || holdSerial <= 0 || value == null || !sameNativeOwner(value) ||
            !value.noControllerMutation) return false
        // This exact Prepare never touched the controller; there is no readback to restore.
        recordFailure(NativeGameModeController.Issue.REQUEST_FAILED)
        finishRestore()
        return true
    }

    private fun finishRestore() {
        restoreRetryRequested = false; pausedActive = false
        restoreRetriedOnStart = false
        pendingTargetMs = null; failedTargetMs = null; liveTargetRetried = false
        automaticTargetMs = null; lastSenderGapUs = 0
        hold = null; nativeObligation = false
        stage = Stage.IDLE; owner = null; route = null
        issue = failedIssue ?: NativeGameModeController.Issue.NONE
    }

    suspend fun shutdown(control: GameControlOwner?) {
        if (holdSerial == 0L) return
        beginRestore(control, lastReceipt, forced = true)
    }

    private companion object {
        const val CLOCK_START_GRACE_MS = 500L
        const val LIVE_TARGET_RETRY_DELAY_MS = 1_000L
        val RESTORING = setOf(Stage.REPORT_OFF, Stage.CLOCK_OFF, Stage.RESTORE)
        val RENEWING = setOf(Stage.HOLD, Stage.REPORT_ON, Stage.CLOCK_ON, Stage.ACTIVE, Stage.RETARGET,
            Stage.REPORT_OFF, Stage.CLOCK_OFF)
    }
}
