/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.utils

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.kavishdevar.librepods.utils.ExactVolumeCheck.Result
import org.junit.Assert.*
import org.junit.Test

class ExactVolumeCheckTest {
    @Test fun requestedGainIsBoundToBothConfirmations() {
        val ok = longArrayOf(5, 81, 79, 79, 81)
        assertEquals(Result.Restored(81, 79, true), ExactVolumeCheck.terminal(ok, 79))
        assertEquals(Result.Unconfirmed, ExactVolumeCheck.terminal(ok, 80))
        assertEquals(Result.Unconfirmed, ExactVolumeCheck.terminal(ok))
        assertEquals(Result.Unconfirmed, ExactVolumeCheck.terminal(longArrayOf(5, 81, 82, 82, 81), 82))
        assertEquals(Result.Unconfirmed, ExactVolumeCheck.terminal(longArrayOf(5, 81, 79, 80, 81), 79))
        assertEquals(Result.Unconfirmed, ExactVolumeCheck.terminal(longArrayOf(5, 81, 79, 79, 80), 79))
    }
    @Test fun bothAcknowledgementsMustMatchTheSingleStep() {
        val ok = longArrayOf(5, 81, 80, 80, 81)
        assertEquals(Result.Restored(81, 80, true), ExactVolumeCheck.terminal(ok))
        for (i in 1..4) {
            assertEquals(Result.Unconfirmed, ExactVolumeCheck.terminal(ok.copyOf().apply { this[i]-- }))
        }
        assertEquals(Result.Unconfirmed, ExactVolumeCheck.terminal(longArrayOf(5, 81, 82, 82, 81)))
        assertEquals(Result.Unconfirmed, ExactVolumeCheck.terminal(longArrayOf(5, 81, 79, 79, 81)))
        assertEquals(Result.Unconfirmed, ExactVolumeCheck.terminal(longArrayOf(5, 128, 127, 127, 128)))
        assertEquals(Result.Unconfirmed, ExactVolumeCheck.terminal(longArrayOf(5, 1, 0, 0, 1)))
        assertEquals(Result.Unconfirmed, ExactVolumeCheck.terminal(ok.copyOf(4)))
        assertEquals(Result.Unconfirmed, ExactVolumeCheck.terminal(null))
    }

    @Test fun aConfirmedRestoreDoesNotProveTheTemporaryStep() {
        assertEquals(Result.Restored(81, 80, false), ExactVolumeCheck.terminal(longArrayOf(9, 81, 80, -1, 81)))
        assertEquals(Result.Unconfirmed, ExactVolumeCheck.terminal(longArrayOf(9, 81, 80, 79, 79)))
        assertEquals(Result.Changed, ExactVolumeCheck.terminal(longArrayOf(7, 81, 80, 80, -1)))
        assertEquals(Result.Blocked, ExactVolumeCheck.terminal(longArrayOf(6, -1, -1, -1, -1)))
        for (state in 1L..4L) assertNull(ExactVolumeCheck.terminal(longArrayOf(state, 81, 80, 80, -1)))
        for (state in listOf(0L, 8L, 10L)) {
            assertEquals(Result.Unconfirmed, ExactVolumeCheck.terminal(longArrayOf(state, 81, 80, 80, 81)))
        }
    }

    @Test fun completionOnlyPollsAndNeverTriggersAnotherStart() = runBlocking {
        val actions = mutableListOf<Int>()
        val result = ExactVolumeCheck.exchange({ true }) {
            actions += it
            if (it == 1) longArrayOf(2, 81, 80, -1, -1) else longArrayOf(5, 81, 80, 80, 81)
        }
        assertEquals(Result.Restored(81, 80, true), result)
        assertEquals(listOf(1, 2), actions)
    }

    @Test fun routeMustBeOwnedThroughoutTheCheck() = runBlocking {
        val actions = mutableListOf<Int>()
        var ready = false
        assertEquals(Result.Blocked, ExactVolumeCheck.exchange({ ready }) { actions += it; null })
        assertTrue(actions.isEmpty())
        ready = true
        val result = ExactVolumeCheck.exchange({ ready }) {
            actions += it
            ready = false
            longArrayOf(3, 81, 80, 80, -1)
        }
        assertEquals(Result.Unconfirmed, result)
        assertEquals(listOf(1, 0), actions)
    }

    @Test fun leavingWhileTheStartReplyIsPendingRequestsCleanup() = runBlocking {
        val actions = mutableListOf<Int>()
        val sent = CompletableDeferred<Unit>()
        val job = launch {
            ExactVolumeCheck.exchange({ true }) {
                actions += it
                if (it == 1) {
                    sent.complete(Unit)
                    awaitCancellation()
                }
                null
            }
        }
        withTimeout(2_000) {
            sent.await()
            job.cancelAndJoin()
        }
        assertEquals(listOf(1, 0), actions)
    }
}
