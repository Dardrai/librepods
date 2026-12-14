/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.screens.apple

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import me.kavishdevar.librepods.utils.MeterPlan
import org.junit.Assert.*
import org.junit.Test

class SealChecksTest {
    @Test fun cancelBeforeDispatchReleasesTheControls() = runBlocking {
        val checks = SealChecks(this) { true }
        checks.start(SealCheck.COMPARISON) { fail("Cancelled before dispatch") }
        checks.stop()
        yield()
        assertFalse(checks.busy)
        var ran = false
        checks.start(SealCheck.FIT) { ran = true }
        yield()
        assertTrue(ran)
        assertFalse(checks.busy)
    }

    @Test fun keepOwnershipThroughCleanupAndRecheckFocusOnRetry() = runBlocking {
        var focused = true
        val checks = SealChecks(this) { focused }
        val release = CompletableDeferred<Unit>()
        checks.start(SealCheck.COMPARISON) {
            try {
                awaitCancellation()
            } finally {
                withContext(NonCancellable) { release.await() }
            }
        }
        yield()
        checks.stop()
        yield()
        checks.start(SealCheck.TIMER) { fail("Cleanup is still running") }
        assertEquals(SealCheck.COMPARISON, checks.running)
        release.complete(Unit)
        kotlinx.coroutines.withTimeout(2_000) { while (checks.busy) yield() }
        focused = false
        checks.start(SealCheck.TIMER) { fail("No focus") }
        assertFalse(checks.busy)
    }

    @Test fun recreatedScreenCannotDiscardOrReplaceTheTrialBeingStopped() {
        val panel = BlindComparisons()
        val trials = MeterPlan.BlindTrials("buds", first = 0)
        val first = requireNotNull(panel.begin(null, trials))
        panel.finish(first, trials.finish(1, "rows"), true, 1, "done")
        val question = requireNotNull(panel.forPair("buds"))
        panel.answer(question, MeterPlan.Answer.FIRST)
        val ready = requireNotNull(panel.forPair("buds"))
        val second = requireNotNull(panel.begin(ready, ready.trials))
        assertNull(panel.forPair("other"))
        assertNull(panel.begin(null, MeterPlan.BlindTrials("other")))
        panel.discard(ready)
        panel.discard(second)
        assertSame(second, panel.forPair("buds"))
        panel.finish(second, null, true, 2, "stopped")
        val stopped = requireNotNull(panel.forPair("buds"))
        assertEquals(2L, stopped.failedSession)
        assertEquals(1, stopped.trials.number)
        panel.discard(stopped)
        assertNull(panel.begin(ready, ready.trials))
        panel.finish(second, null, true, 2, "late")
        assertNull(panel.forPair("buds"))
    }

    @Test fun staleCallbacksCannotOverwriteNewResults() {
        val panel = BlindComparisons()
        val trials = MeterPlan.BlindTrials("buds")
        val old = requireNotNull(panel.begin(null, trials))
        panel.finish(old, null, false, 1, "setup failed")
        val prompt = requireNotNull(panel.forPair("buds"))
        assertSame(trials, prompt.trials)
        val retry = requireNotNull(panel.begin(prompt, trials))
        panel.finish(old, null, true, 1, "late")
        assertSame(retry, panel.forPair("buds"))
        panel.finish(retry, trials.finish(1, "rows"), true, 1, "done")
        val question = requireNotNull(panel.forPair("buds"))
        panel.answer(question, MeterPlan.Answer.FIRST)
        val answered = panel.forPair("buds")
        panel.answer(question, MeterPlan.Answer.SECOND)
        panel.discard(question)
        assertSame(answered, panel.forPair("buds"))
    }
}
