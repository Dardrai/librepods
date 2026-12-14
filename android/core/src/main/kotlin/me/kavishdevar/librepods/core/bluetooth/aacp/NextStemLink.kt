/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** One opportunity per witnessed Classic link loss, scoped to this paired device instance. */
internal class NextStemLink(private val now: () -> Long) {
    private val deadline = MutableStateFlow(0L)
    val expiresAt = deadline.asStateFlow()
    private var dropped = false

    @Synchronized fun arm() {
        dropped = false
        deadline.value = now() + 120_000L
    }

    @Synchronized fun cancel() {
        deadline.value = 0L
        dropped = false
    }

    @Synchronized fun disconnected(classic: Boolean, automatic: Boolean = false) {
        if (!classic) return
        if (automatic || deadline.value > now()) dropped = true else cancel()
    }

    // Consume on the first new control attachment, even if it is busy or fails.
    // A settings-only reconnect is never a reason to run the experiment.
    @Synchronized fun take(automatic: Boolean = false): Long? {
        val start = now()
        val until = if (automatic) start + 12_000L else deadline.value
        val allowed = dropped && until > start
        cancel()
        return until.takeIf { allowed }
    }
}
