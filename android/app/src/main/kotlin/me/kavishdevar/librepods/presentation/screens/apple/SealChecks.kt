/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.screens.apple

import androidx.compose.runtime.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

internal enum class SealCheck { FIT, ENCODER, VOLUME, TIMER, COMPARISON }

/** One owner for all checks in this screen's scope, including their cleanup. */
internal class SealChecks(
    private val scope: CoroutineScope,
    private val canStart: () -> Boolean,
) {
    private class Active(val kind: SealCheck, val job: Job)
    private var active by mutableStateOf<Active?>(null)
    val running get() = active?.kind
    val busy get() = active != null

    fun start(kind: SealCheck, block: suspend CoroutineScope.() -> Unit) {
        if (busy || !canStart()) return
        val job = scope.launch(start = CoroutineStart.LAZY, block = block)
        active = Active(kind, job)
        // Also runs when the screen loses focus before the coroutine gets a turn.
        job.invokeOnCompletion { if (active?.job === job) active = null }
        job.start()
    }

    fun stop() { active?.job?.cancel() }
}
