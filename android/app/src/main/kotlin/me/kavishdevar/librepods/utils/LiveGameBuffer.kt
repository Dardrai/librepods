/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.utils

/** Adaptive targets, feedback retries and source loss for one uninterrupted sender hold. */
internal class LiveGameBuffer(private val ports: NativeGameModePorts) {
    private var pendingTargetMs: Int? = null
    private var failedTargetMs: Int? = null
    private var liveTargetRetried = false
    private var liveTargetRetryAtMs = 0L
    private var automaticTargetMs: Int? = null
    private var lastSenderGapUs = 0L
    private var lastBufferAdjustmentMs = 0L
    private var sourceBaseline: Long? = null
    private var liveRepairUsed = false

    val requestedMs get() = pendingTargetMs ?: failedTargetMs

    fun resetAdaptation() {
        automaticTargetMs = null
    }

    fun begin(value: GameNativeReceipt) {
        sourceBaseline = value.expiredSourceUnits
        liveRepairUsed = false
    }

    fun refilled(value: GameNativeReceipt) {
        sourceBaseline = value.expiredSourceUnits
    }

    fun reset() {
        pendingTargetMs = null
        failedTargetMs = null
        liveTargetRetried = false
        lastSenderGapUs = 0
        resetAdaptation()
    }

    fun needsRepair(value: GameNativeReceipt, empty: Boolean): Boolean {
        if (liveRepairUsed || (!lostSourceTime(value) && !empty)) return false
        liveRepairUsed = true
        pendingTargetMs = null
        failedTargetMs = null
        resetAdaptation()
        return true
    }

    private fun lostSourceTime(value: GameNativeReceipt): Boolean {
        val current = value.expiredSourceUnits ?: return false
        val baseline = sourceBaseline
        if (baseline == null || current < baseline) {
            sourceBaseline = current
            return false
        }
        return current - baseline >= 3 // Three irrecoverable 10 ms source slots on this sender.
    }

    fun activeTarget(value: GameNativeReceipt, minimum: Int, adaptive: Boolean): Int {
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

    fun shouldSend(target: Int, current: Int, host: NativeGameModePolicy.Host): Boolean {
        val retryAllowed = target != failedTargetMs || (!liveTargetRetried && ports.nowMs() >= liveTargetRetryAtMs)
        return retryAllowed && (target != current || failedTargetMs != null) &&
            NativeGameModePolicy.canTarget(host, target, ports.nowMs())
    }

    fun sent(target: Int, write: GameTargetWrite): Boolean {
        liveTargetRetried = target == failedTargetMs
        pendingTargetMs = target
        if (write.sent || write.mayHaveReachedRemote) return true
        finish(false)
        return false
    }

    fun finish(confirmed: Boolean): Int {
        val target = checkNotNull(pendingTargetMs)
        failedTargetMs = if (confirmed) null else target
        liveTargetRetryAtMs = ports.nowMs() + 1_000
        pendingTargetMs = null
        return target
    }
}
