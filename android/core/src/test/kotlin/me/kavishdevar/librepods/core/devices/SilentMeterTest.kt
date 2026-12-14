/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.devices

import kotlinx.coroutines.runBlocking
import me.kavishdevar.librepods.core.bluetooth.aacp.MeterFeed
import me.kavishdevar.librepods.core.bluetooth.aacp.MeterReading
import me.kavishdevar.librepods.core.bluetooth.aacp.SplNoise
import me.kavishdevar.librepods.core.bluetooth.att.SilentModeResult
import org.junit.Assert.*
import org.junit.Test

class SilentMeterTest {
    private var time = 3_000L
    private var fresh = true
    private var active = false
    private var starts = 0
    private var stops = 0
    private val trace = SilentMeter({ time }, { time += it })

    private fun run(beat: Boolean = true, restored: Boolean = true, lose: Boolean = false) = runBlocking {
        trace.run(MeterFeed {
            if (!fresh || active && lose) null
            else listOf(MeterReading(time - 100, IntArray(16), intArrayOf(37, 0, 40, 0, 60, 12), 21, 35))
        }, { true }, {
            SplNoise(1, primaryRole = 2, received = time / 100, bandsDb = listOf(time.toDouble()), ageMs = 0)
        }, { monitor ->
            starts++
            time += 350
            active = true
            try { monitor { beat } } finally { active = false; stops++ }
            time += 400
            if (restored) SilentModeResult.RESTORED else SilentModeResult.UNCONFIRMED
        }, {})
    }

    @Test fun excludesTransitionsAndKeepsZeroReadingsWithActiveRoomSensor() {
        run()
        assertTrue(trace.summary(), "Full windows · before / during / after 40 / 100 / 40" in trace.summary())
        assertTrue("10 heartbeats" in trace.summary() && "varied true" in trace.summary())
        val rows = trace.csv()!!.lines().drop(1)
        assertTrue(rows.all { it.split(',').size == 26 })
        assertTrue(rows[40].startsWith("1,4350,0,21,35,60,12,"))
        assertTrue(rows[140].startsWith("2,14750,0,21,35,60,12,"))
        assertEquals(1, stops)
    }

    @Test fun noBaselineBlocksMode() {
        fresh = false
        run()
        assertEquals(0, starts)
        assertNull(trace.csv())
    }

    @Test fun failedHeartbeatExitsEarlyAndStillChecksReturn() {
        run(beat = false)
        assertEquals(1, stops)
        assertTrue("Incomplete windows · before / during / after 40 / 10 / 40" in trace.summary())
    }

    @Test fun noReportsDuringModeIsDifferentFromZero() {
        run(lose = true)
        assertEquals(1, stops)
        assertTrue("Incomplete windows · before / during / after 40 / 0 / 40" in trace.summary())
    }

    @Test fun unknownExitNeverLabelsReadingsAsAfter() {
        run(restored = false)
        assertTrue("Mode exit unconfirmed" in trace.summary())
        assertTrue(trace.csv()!!.lines().none { it.startsWith("2,") })
    }
}
