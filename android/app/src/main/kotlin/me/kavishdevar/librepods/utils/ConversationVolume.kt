/* Copyright (C) 2026 LibrePods contributors; GPL-3.0-or-later. */
package me.kavishdevar.librepods.utils

import me.kavishdevar.librepods.core.devices.AppleSettings
import kotlin.math.abs

internal fun AppleSettings.validConversationLevels(): Boolean =
    conversationAwarenessVolume in 0f..100f && conversationAwarenessReducedVolume in 0f..conversationAwarenessVolume

/** The app may restore volume only while its own last write still owns it. */
class ConversationVolume {
    var owner: Any? = null
        private set
    var speaking = false
        private set
    private var original: Int? = null
    private var expected: Int? = null
    private var target: Int? = null
    private var overridden = false
    private var stepSize = 1
    var pauseOnly = false
        private set

    fun owns(owner: Any): Boolean = this.owner === owner

    fun begin(current: Int, maximum: Int, percent: Number, relative: Boolean, stage: Int, owner: Any,
        captureActive: Boolean = false, reducedPercent: Number? = null, pauseMusic: Boolean = false): Boolean {
        if (captureActive || stage !in 1..3 || (stage != 1 && (!owns(owner) || !speaking))) return false
        val first = percent.toDouble()
        val second = reducedPercent?.toDouble()
        if (maximum < 0 || current !in 0..maximum || first !in 0.0..100.0 ||
            (second != null && second !in 0.0..100.0)) return false
        if (!owns(owner)) { clear(); this.owner = owner }
        if (!speaking) {
            if (original == null || expected != current) original = current
            expected = current
            overridden = false
            pauseOnly = pauseMusic
        }
        speaking = true
        if (overridden) return true
        val baseline = checkNotNull(original)
        if (pauseOnly) {
            // Finish any previous owned restore, but never duck the paused player.
            transition(current, baseline)
            return true
        }
        val scale = if (relative) baseline else maximum
        fun level(value: Double): Int {
            // A nonzero setting should not silently turn a quiet track into a mute.
            if (value == 0.0 || scale == 0) return 0
            return (scale * value / 100).toInt().coerceAtLeast(1)
        }
        val cap = level(first)
        val reduced = second?.let { level(it.coerceAtMost(first)) } ?: level(first * 0.6)
        // Only stage 3 may bring a quieter second stage back up to the first level.
        val next = minOf(if (stage == 3) baseline else current, if (stage == 2) reduced else cap)
        transition(current, next)
        return true
    }

    private fun transition(current: Int, next: Int) {
        if (target == next) return
        target = next
        // At most ten writes per fade even on Android devices with 100+ volume steps.
        stepSize = (abs(next - current) + 9) / 10
    }

    fun end(current: Int, owner: Any): Boolean {
        if (!owns(owner)) return false
        if (!speaking) return false
        speaking = false
        if (overridden || original == null || expected != current) {
            original = null
            target = null
            return false
        }
        transition(current, checkNotNull(original))
        return true
    }

    fun step(current: Int, owner: Any): Int? {
        if (!owns(owner)) return null
        val destination = target ?: return null
        if (expected != current) {
            overridden = true
            original = null
            target = null
            return null
        }
        if (current == destination) {
            if (!speaking) { original = null; target = null }
            return null
        }
        val delta = (destination - current).coerceIn(-stepSize, stepSize)
        return (current + delta).also { expected = it }
    }

    /** Returns a restore only while this connection still owns its last volume write. */
    fun cancel(current: Int, owner: Any, restoreAllowed: Boolean = true): Int? {
        if (!owns(owner)) return null
        val restore = original?.takeIf { restoreAllowed && !overridden && expected == current && it != current }
        clear()
        return restore
    }

    private fun clear() {
        owner = null
        pauseOnly = false
        speaking = false
        original = null
        expected = null
        target = null
        overridden = false
    }
}
