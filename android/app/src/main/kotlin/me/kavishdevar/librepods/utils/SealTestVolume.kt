/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.utils

import kotlinx.coroutines.delay

/** A single run. A null reading means the original media route or controls are no longer available. */
internal class SealTestVolume(
    private val original: Int,
    maximum: Int,
    private val read: () -> Int?,
    private val write: (Int) -> Unit,
) {
    // Match the verified 12/25 Pixel run. Never round up on an odd-length scale.
    private val target = maximum / 2
    private var restorePending = false
    private var requestedAt: Long? = null
    private var confirmedAt: Long? = null
    private val setupTimeoutMs = 500L

    init {
        require(original in 1..maximum && target > 0)
    }

    enum class State { WAIT, READY, CHANGED, UNAVAILABLE }

    // Called while the player keeps sending silence. Write once and wait for a stable readback.
    fun prepare(now: Long): State {
        val index = read()
        val sent = requestedAt
        if (sent == null) {
            if (index == null) return State.UNAVAILABLE
            if (index != original) return State.CHANGED
            if (original == target) return State.READY
            restorePending = true
            requestedAt = now
            write(target)
            return State.WAIT
        }
        if (index == target) {
            val since = confirmedAt ?: now.also { confirmedAt = it }
            return if (now - since >= 200) State.READY else State.WAIT
        }
        if (confirmedAt == null && index == original && now - sent < setupTimeoutMs) return State.WAIT
        restorePending = false
        return if (index == null || confirmedAt == null && index == original) State.UNAVAILABLE else State.CHANGED
    }

    fun unchanged(index: Int? = read()): Boolean {
        if (index == target) return true
        restorePending = false
        return false
    }

    // Stop can beat the first asynchronous volume change. The old level
    // alone cannot confirm a restore while the test write is outstanding.
    private suspend fun awaitSetup(now: Long): Int? {
        var remaining = (checkNotNull(requestedAt) + setupTimeoutMs - now).coerceIn(0L, setupTimeoutMs)
        while (true) {
            val index = read()
            if (index != original) return index
            if (remaining == 0L) return null
            val wait = minOf(remaining, 25L)
            delay(wait)
            remaining -= wait
        }
    }

    /** Called with audio muted and flushed, before the app gives up focus. */
    suspend fun restore(now: Long = requestedAt ?: 0L): Boolean {
        if (!restorePending) return true
        restorePending = false
        if (confirmedAt == null) {
            val level = awaitSetup(now) ?: return false
            if (level != target) return true // Preserve an explicit volume change.
        }
        // Allow already submitted Bluetooth audio to drain before changing the level again.
        repeat(12) {
            delay(25)
            if (read() != target) return true
        }
        write(original)
        repeat(20) {
            when (read()) {
                original -> return true
                target -> delay(25)
                else -> return false
            }
        }
        return read() == original
    }
}
