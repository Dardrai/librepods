/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.core.bluetooth.aacp.types.AudioSource
import me.kavishdevar.librepods.core.bluetooth.aacp.types.AudioSourceType
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class StemDiscoveryTrialTest {
    private val request = "00000400010003000000000000000000".hexToByteArray()
    private val accepted = "010004000000010003000000000000000000".hexToByteArray()
    private val fast = "040004004500".hexToByteArray()
    private val media = AudioSource(MacAddress("06:05:04:03:02:01"), AudioSourceType.MEDIA)
    private val playing = "040004000e0001020304050602".hexToByteArray()
    private val output = ByteArrayOutputStream()

    private class SocketInput(vararg responses: ByteArray) : InputStream() {
        private val frames = responses.iterator()
        private val closed = CountDownLatch(1)
        override fun read(): Int = error("Expected a complete frame")
        override fun read(bytes: ByteArray): Int {
            if (frames.hasNext()) return frames.next().also { it.copyInto(bytes) }.size
            closed.await(5, TimeUnit.SECONDS)
            return -1
        }
        override fun close() = closed.countDown()
    }

    private fun info(build: String) = "040004001d000000000000".hexToByteArray() +
        listOf("", "A3064", "", "", "", "", "", "", "", "", build)
            .joinToString("\u0000", postfix = "\u0000").encodeToByteArray()

    @Test fun controlHasTheSameHandshakeAndNeverPrimes() {
        val trial = StemDiscoveryTrial(StemDiscoveryMode.CONTROL)
        SocketInput(accepted, "040004000e0000000000000000".hexToByteArray()).use {
            assertTrue(trial.first(it, output) { true })
        }
        assertArrayEquals(request, output.toByteArray())
    }

    @Test fun capturedMediaCanContinueOnTheSameHost() {
        val trial = StemDiscoveryTrial(StemDiscoveryMode.FAST_CONNECT, media)
        SocketInput(accepted, playing, playing).use { assertTrue(trial.first(it, output) { true }) }
        assertArrayEquals(request + fast, output.toByteArray())
    }

    @Test fun mediaTrialStopsOnAChangedHostOrInvalidSourceEvenAfterAMatch() {
        val terminal = listOf(
            "040004000e0002020304050602", // Different media host
            "040004000e0001020304050600", // Idle
            "040004000e0001020304050601", // Call
            "040004000e0001020304050604", "040004000e0001020304050606", "040004000e00010203040506ff",
            "040004000e0000000000000002", "040004000e00ffffffffffff02", // Invalid media addresses
            "040004000e", "040004000e00010203040506", "040004000e0101020304050602"
        )
        for (frame in terminal) {
            output.reset()
            val trial = StemDiscoveryTrial(StemDiscoveryMode.FAST_CONNECT, media)
            SocketInput(accepted, playing, frame.hexToByteArray()).use {
                assertFalse(trial.first(it, output) { true })
            }
            assertArrayEquals(request, output.toByteArray())
        }
    }

    @Test fun duplicateAcceptanceAndSecondAttemptCannotDuplicateFastConnect() {
        val trial = StemDiscoveryTrial(StemDiscoveryMode.FAST_CONNECT)
        SocketInput(accepted, info("9B47"), accepted).use {
            assertTrue(trial.first(it, output) { true })
            assertFalse(trial.first(it, output) { true })
        }
        assertArrayEquals(request + fast, output.toByteArray())
    }

    @Test fun malformedRejectedOrUnsupportedHandshakeAndClosedSocketNeverPrime() {
        val rejected = accepted.copyOf().apply { this[4] = 1 }
        val unsupported = accepted.copyOf().apply { this[8] = 4 }
        for (frame in listOf(rejected, unsupported, accepted.copyOf(14), accepted)) {
            output.reset()
            val trial = StemDiscoveryTrial(StemDiscoveryMode.FAST_CONNECT)
            assertFalse(trial.first(ByteArrayInputStream(frame), output) { true })
            assertArrayEquals(request, output.toByteArray())
        }
    }

    @Test fun staleSessionBeforeHandshakeWritesNothing() {
        val reasons = mutableListOf<String>()
        val trial = StemDiscoveryTrial(StemDiscoveryMode.FAST_CONNECT) { reasons += it }
        SocketInput(accepted).use { assertFalse(trial.first(it, output) { false }) }
        assertEquals(0, output.size())
        assertEquals(listOf("control session changed before handshake"), reasons)
    }

    @Test fun cancellationAfterAcceptanceAndBeforeTheSlotSkipsTheCommand() {
        val trial = StemDiscoveryTrial(StemDiscoveryMode.FAST_CONNECT)
        var calls = 0
        SocketInput(accepted).use { assertFalse(trial.first(it, output) { ++calls == 1 }) }
        assertArrayEquals(request, output.toByteArray())
    }

    @Test fun changedOwnerActivityOrFirmwareInTheEarlyBurstCancelsFastConnect() {
        val terminal = listOf("020004000000", "040004004700", "0400040009000600000000",
            "040004000e0001020304050601", "040004000e0001020304050602", "040004001d00")
        for (event in terminal.map { it.hexToByteArray() } + listOf(info("9A348"))) {
            output.reset()
            val trial = StemDiscoveryTrial(StemDiscoveryMode.FAST_CONNECT)
            SocketInput(accepted, event).use { assertFalse(trial.first(it, output) { true }) }
            assertArrayEquals(request, output.toByteArray())
        }
    }

    @Test fun refusalNamesTheFailedCheckWithoutLoggingThePacket() {
        val events = java.util.concurrent.CopyOnWriteArrayList<String>()
        val trial = StemDiscoveryTrial(StemDiscoveryMode.FAST_CONNECT) { events.add(it) }
        val call = "040004000e0001020304050601".hexToByteArray()
        SocketInput(accepted, call).use { assertFalse(trial.first(it, output) { true }) }
        assertEquals(listOf("handshake accepted", "busy source type=1"), events)
        assertArrayEquals(request, output.toByteArray())
    }

    @Test fun completionCannotOverwriteTheFirstResult() {
        for (initial in listOf(false, true)) {
            val trial = StemDiscoveryTrial(StemDiscoveryMode.CONTROL)
            trial.finish(initial)
            trial.finish(!initial)
            assertEquals(initial, trial.awaitRequest())
        }
    }
}
