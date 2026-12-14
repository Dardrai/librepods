/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.utils

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

/** Match the elapsed gap after each blind segment, including the mode-specific
 * Off transaction. Never hold a live track, delay restoration, or hurry cleanup. */
internal object MeterTail {
    private const val GAP_MS = 2_000L
    private const val IDLE_MS = 350L
    private const val RECHECK_MS = 250L

    suspend fun await(
        endedAt: Long, now: () -> Long, sleep: suspend (Long) -> Unit = { delay(it) },
        beforeRestart: (suspend () -> Unit)? = null,
    ) {
        fun remaining() = (GAP_MS - (now() - endedAt)).also { check(it in 0L..GAP_MS) }
        currentCoroutineContext().ensureActive()
        if (beforeRestart != null) {
            val left = remaining()
            check(left >= IDLE_MS)
            // Verify ownership near the end, after at least the original idle gap.
            sleep(maxOf(IDLE_MS, left - RECHECK_MS))
            remaining()
            beforeRestart()
        }
        val padding = remaining()
        if (padding > 0) sleep(padding)
        currentCoroutineContext().ensureActive()
        // Allow scheduler jitter on the final wake, never extra time for cleanup.
        check(now() - endedAt in GAP_MS..(GAP_MS + 50L))
    }
}
