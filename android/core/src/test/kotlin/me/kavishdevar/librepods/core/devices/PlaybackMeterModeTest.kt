/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.devices

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.kavishdevar.librepods.core.bluetooth.aacp.SplNoise
import me.kavishdevar.librepods.core.bluetooth.att.SilentModeResult
import org.junit.Assert.*
import org.junit.Test

class PlaybackMeterModeTest {
    private val baseline = SplNoise(1, primaryRole = 2, received = 5, ageMs = 0, bandsDb = List(8) { 0.0 })
    @Volatile private var reading: SplNoise? = baseline
    @Volatile private var clock = 100L
    private val events = mutableListOf<String>()

    private fun mode(
        exit: SilentModeResult = SilentModeResult.RESTORED, current: Boolean = true,
        readOff: suspend (() -> Boolean) -> Boolean = { it() },
    ) =
        PlaybackMeterMode({ current }, { reading }, { permitted, monitor ->
            check(permitted())
            events += "on"
            try { monitor { true } } finally { events += "off" }
            exit
        }, readOff, { clock })

    private fun stop() { events += "stop" }

    @Test fun ordinaryProofIsReadOnlyAndScopedToOneLivePlayer() = runBlocking {
        val mode = mode { permitted -> events += "read"; permitted() }
        assertTrue(mode.verifyOff { true })
        assertFalse(mode.verifyOff { true })
        assertTrue(mode.canRestoreVolume)
        val closed = mode().also { it.close() }
        assertFalse(closed.verifyOff { true })
        assertEquals(listOf("read"), events)
    }

    @Test fun failedOrdinaryReadBlocksTestModeAndVolumeRestore() {
        var owned = true
        val lost = mode { owned = false; true }
        val denied = mode { false }
        for (m in listOf(lost, denied)) {
            runBlocking { assertFalse(m.verifyOff { m !== lost || owned }) }
            assertFalse(m.canRestoreVolume)
            assertFalse(m.report("", true, true).verified)
            assertThrows(IllegalStateException::class.java) {
                runBlocking { m.run({ true }, ::stop) { fail() } }
            }
        }
        assertTrue(events.isEmpty())
    }

    @Test fun ordinaryReadAfterVerifiedModeExitMustStillPass() = runBlocking {
        val mode = mode { false }
        mode.run({ true }, ::stop) { fresh ->
            reading = baseline.copy(received = 6)
            withTimeout(5_000) { while (!fresh()) delay(10) }
        }
        assertTrue(mode.canRestoreVolume)
        assertFalse(mode.verifyOff { true })
        assertFalse(mode.canRestoreVolume)
        assertFalse(mode.report("", true, true).verified)
        assertEquals(listOf("on", "stop", "off"), events)
    }

    @Test fun requiresOwnedPlaybackAndLiveSessionBeforeEntering() {
        fun denied(mode: PlaybackMeterMode, owns: Boolean = true) {
            assertThrows(IllegalStateException::class.java) {
                runBlocking { mode.run({ owns }, ::stop) { fail("Unexpected measurement") } }
            }
            assertTrue(mode.canRestoreVolume)
        }
        denied(mode(), owns = false)
        denied(mode(current = false))
        denied(mode().also { it.close() })
        reading = null
        denied(mode())
        assertTrue(events.isEmpty())
    }

    @Test fun freshProofNeedsANewReportExpiresAndCannotEscapeTheRun() {
        val mode = mode()
        lateinit var proof: () -> Boolean
        runBlocking {
            mode.run({ true }, ::stop) { fresh ->
                proof = fresh
                assertFalse(mode.canRestoreVolume)
                assertFalse(fresh())
                reading = baseline.copy(received = 6, ageMs = 500)
                withTimeout(5_000) { while (!fresh()) delay(10) }
                clock += 1_751
                assertFalse(fresh())
                clock = 100
                assertTrue(fresh())
            }
        }
        assertFalse(proof())
        assertTrue(mode.canRestoreVolume)
        val report = mode.report("numeric details", true, true)
        assertTrue(report.verified)
        assertFalse(report.cleanup.contains("numeric details"))
        assertFalse(report.cleanup.contains("SPL0"))
        assertFalse(mode.report("SET status 0/0", false, true).verified)
        assertFalse(mode.report("", true, false).verified)
        assertFalse(mode.report("", true, null).verified)
        assertFalse(mode().report("", true, true).verified)
        assertThrows(IllegalStateException::class.java) {
            runBlocking { mode.run({ true }, ::stop) { fail("Second entry") } }
        }
        assertEquals(listOf("on", "stop", "off"), events)
    }

    @Test fun heartbeatWithoutNewTelemetryNeverAuthorizesPlayback() {
        val mode = mode()
        assertThrows(IllegalStateException::class.java) {
            runBlocking {
                mode.run({ true }, ::stop) { fresh ->
                    delay(1_200)
                    assertFalse(fresh())
                }
            }
        }
        assertEquals(listOf("on", "stop", "off"), events)
        assertTrue(mode.canRestoreVolume)
    }

    @Test fun interruptedPlayerStopsBeforeExitAndOnlyVerifiedOffAllowsRestore() {
        for (exit in listOf(SilentModeResult.RESTORED, SilentModeResult.UNCONFIRMED)) {
            events.clear()
            val mode = mode(exit)
            assertThrows(CancellationException::class.java) {
                runBlocking { mode.run({ true }, ::stop) { throw CancellationException("Stop") } }
            }
            assertEquals(listOf("on", "stop", "off"), events)
            assertEquals(exit == SilentModeResult.RESTORED, mode.canRestoreVolume)
        }
    }
}
