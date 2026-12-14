/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class EarTipFitTransportTest {
    private val start = byteArrayOf(4, 0, 4, 0, 0x21, 0, 1, 1, 0, 0)
    private val stop = byteArrayOf(4, 0, 4, 0, 0x21, 0, 1, 3, 0, 0)
    private val ack = byteArrayOf(4, 0, 4, 0, 0x21, 0, 1, 2, 2, 0, 0, 0)
    private val full = ByteBuffer.allocate(188).order(ByteOrder.LITTLE_ENDIAN).apply {
        put(byteArrayOf(4, 0, 4, 0, 0x21, 0, 1, 3, 0xb2.toByte(), 0, 0, 0))
        repeat(44) { putFloat(1f) }
    }.array()

    private val original = Any()
    private var current = original
    private var now = 100L
    private val writes = mutableListOf<Pair<Any, ByteArray>>()
    private val events = mutableListOf<String>()
    private var onStart: () -> Boolean = { true }
    private val fit = EarTipFitTransport(
        current = { current },
        nowNanos = { now },
        log = { events += it },
        write = { source, bytes, beforeWrite ->
            assertSame(current, source)
            beforeWrite()
            writes += source to bytes
            if (bytes.contentEquals(start)) onStart() else true
        },
        ackTimeoutMs = 100,
        resultTimeoutMs = 100,
    )

    private fun assertStartedAndStopped() {
        assertEquals(2, writes.size)
        assertArrayEquals(start, writes.first().second)
        assertArrayEquals(stop, writes.last().second)
        assertTrue(writes.all { it.first === original })
    }

    @Test fun onlyFreshDataAfterTheAckAndPlaybackCanFinishTheTest() = runBlocking {
        onStart = {
            assertFalse(fit.receive(original, ack.copyOf().apply { set(6, 2) }, now))
            fit.receive(original, ack, now - 1)
            fit.receive(original, full, now)
            assertFalse("ack" in events)
            fit.receive(original, ack, now)
            fit.receive(original, full, now)
            now++
            true
        }
        val measured = fit.run(original) {
            assertTrue("ack" in events)
            fit.receive(original, full, now - 1)
            fit.receive(Any(), full, now)
            assertFalse("result" in events)
            fit.receive(original, full, now)
        }
        assertEquals(EarTipFit.decode(full), measured)
        assertStartedAndStopped()
    }

    @Test fun failedOrMalformedAckDoesNotStartPlayback() = runBlocking {
        for (frame in listOf(ack.copyOf().apply { set(10, 1) }, ack.copyOf(11), ack + 0.toByte())) {
            now += 10_000_000_000L
            writes.clear()
            onStart = { fit.receive(original, frame, now) }
            assertNull(fit.run(original) { fail("Unexpected playback") })
            assertStartedAndStopped()
        }
    }

    @Test fun errorShortReplyOrMalformedResultFailsAndStops() = runBlocking {
        onStart = { fit.receive(original, ack, now) }
        val rejected = ack.copyOf().apply { set(7, 3); set(10, 3) }
        for (frame in listOf(rejected, full.copyOf(187), full.copyOf().apply { set(10, 1) })) {
            now += 10_000_000_000L
            writes.clear()
            assertNull(fit.run(original) {
                fit.receive(original, frame, now)
                fit.receive(original, full, now)
            })
            assertStartedAndStopped()
        }
    }

    @Test fun failedWriteStillAttemptsOneStopAndDrainsDelayedReplies() = runBlocking {
        onStart = { false }
        assertNull(fit.run(original) { fail("No ACK") })
        assertNull(fit.run(original) { fail("Cooldown") })
        assertTrue("cooldown" in events)
        fit.receive(original, ack, now)
        fit.receive(original, full, now)
        assertStartedAndStopped()
    }

    @Test fun twoTimeoutsAreDistinctAndReleaseTheSlot() = runBlocking {
        assertNull(fit.run(original) { fail("No ACK") })
        assertTrue("ack-timeout" in events)
        assertStartedAndStopped()
        writes.clear()
        now += 10_000_000_000L
        onStart = { fit.receive(original, ack, now) }
        assertNull(fit.run(original) { events += "play" })
        assertTrue("play" in events && "result-timeout" in events)
        assertStartedAndStopped()
    }

    @Test fun concurrentStartIsRejectedAndCancellationCleansUp() = runBlocking {
        val first = async(start = CoroutineStart.UNDISPATCHED) { fit.run(original) { fail("No ACK") } }
        assertNull(fit.run(original) { fail("Busy") })
        assertTrue("busy" in events)
        first.cancelAndJoin()
        assertTrue(first.isCancelled)
        assertStartedAndStopped()
    }

    @Test fun socketReplacementTransfersStopToRetiredWriterAndDoesNotTouchNewSocket() = runBlocking {
        val first = async(start = CoroutineStart.UNDISPATCHED) { fit.run(original) { fail("No ACK") } }
        assertArrayEquals(stop, fit.retire(original))
        current = Any()
        assertNull(fit.retire(original))
        assertNull(first.await())
        assertEquals(1, writes.size)
        assertNull(fit.run(original) { fail("Stale socket") })
        onStart = { fit.receive(current, ack, now) }
        val second = fit.run(current) {
            fit.receive(original, full, now)
            assertFalse("result" in events)
            fit.receive(current, full, now)
        }
        assertEquals(EarTipFit.decode(full), second)
        assertTrue(writes.drop(1).all { it.first === current })
    }

    @Test fun primaryChangeCancelsEvenAnAlreadyQueuedResult() = runBlocking {
        onStart = { fit.receive(original, ack, now) }
        assertNull(fit.run(original) {
            fit.receive(original, full, now)
            fit.primaryChanged(original)
        })
        assertStartedAndStopped()
    }

    @Test fun cancellationDuringPlaybackStopsAndRethrows() = runBlocking {
        onStart = { fit.receive(original, ack, now) }
        val started = CompletableDeferred<Unit>()
        val job = async(start = CoroutineStart.UNDISPATCHED) {
            fit.run(original) {
                started.complete(Unit)
                kotlinx.coroutines.awaitCancellation()
            }
        }
        started.await()
        job.cancelAndJoin()
        assertTrue(job.isCancelled)
        assertStartedAndStopped()
    }
}
