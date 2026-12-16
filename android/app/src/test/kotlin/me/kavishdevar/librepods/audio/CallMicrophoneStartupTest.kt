/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.audio

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CallMicrophoneStartupTest {
    @Test fun delayedFirstPcmAfterTwoSecondsStillStarts() = runTest {
        val result = awaitCallMicrophone(7, { true }, {
            MicrophoneState(if (currentTime < 2100) MicrophonePhase.STARTING else MicrophonePhase.CAPTURING, 8)
        }, { true })
        assertTrue(result)
        assertEquals(2100L, currentTime)
    }

    @Test fun helperFailureAndNormalCallEndAbortThePendingStartImmediately() = runTest {
        val pending = { MicrophoneState(MicrophonePhase.STARTING, 8) }
        val error = runCatching {
            awaitCallMicrophone(7, { true }, pending, { true }) {
                check(currentTime < 75) { "route lost" }
                true
            }
        }.exceptionOrNull()
        assertEquals("route lost", error?.message)
        assertEquals(75L, currentTime)
        assertFalse(awaitCallMicrophone(7, { true }, pending, { true }) { currentTime < 150 })
        assertEquals(150L, currentTime)
    }

    @Test fun queuedRetryIgnoresThePreviousFailureUntilItsOwnCaptureStarts() = runTest {
        awaitCallMicrophone(7, { true }, {
            when (currentTime) {
                0L -> MicrophoneState(MicrophonePhase.ERROR, 7)
                25L -> MicrophoneState(MicrophonePhase.STARTING, 8)
                else -> MicrophoneState(MicrophonePhase.CAPTURING, 8)
            }
        }, { currentTime >= 25 })
        assertEquals(50L, currentTime)
    }

    @Test fun queuedStartCannotExtendTheHelperDeadline() = runTest {
        val error = runCatching {
            awaitCallMicrophone(7, { true }, { MicrophoneState(MicrophonePhase.STARTING, 8) }, { true }, remainingMs = 400)
        }.exceptionOrNull()
        assertEquals(400L, currentTime)
        assertEquals(IllegalStateException::class.java, error?.javaClass)
    }

    @Test fun missingPcmFailsTheCallInsteadOfAllowingAnAutomaticRetry() = runTest {
        val error = runCatching {
            awaitCallMicrophone(7, { true }, { MicrophoneState(MicrophonePhase.STARTING, 8) }, { true })
        }.exceptionOrNull()
        assertEquals(5_000L, currentTime)
        // CancellationException also extends IllegalStateException, but bypasses the failed-call latch.
        assertEquals(IllegalStateException::class.java, error?.javaClass)
    }

    @Test fun ownerCancellationStillPropagates() = runTest {
        val error = runCatching {
            withTimeout(100) {
                awaitCallMicrophone(7, { true }, { MicrophoneState(MicrophonePhase.STARTING, 8) }, { true })
            }
        }.exceptionOrNull()
        assertTrue(error is CancellationException)
        assertEquals(100L, currentTime)
    }

    @Test fun unrelatedCaptureOrRetiredInputNeverSatisfiesStart() = runTest {
        for (phase in listOf(MicrophonePhase.CAPTURING, MicrophonePhase.ERROR, MicrophonePhase.STOPPING)) {
            val error = runCatching {
                awaitCallMicrophone(7, { true }, { MicrophoneState(phase, 8) }, { phase != MicrophonePhase.CAPTURING })
            }.exceptionOrNull()
            assertEquals(IllegalStateException::class.java, error?.javaClass)
        }
        assertEquals(0L, currentTime)
    }
}
