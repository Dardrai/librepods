/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.utils

import android.app.Application
import android.os.Looper
import me.kavishdevar.librepods.utils.EldCodecBoundaryTest.Codec
import me.kavishdevar.librepods.utils.EldCodecBoundaryTest.Device
import me.kavishdevar.librepods.utils.EldCodecBoundaryTest.Native
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = Application::class)
class EldFailureWatchdogTest {
    private val address = byteArrayOf(1, 2, 3, 4, 5, 6)
    private val initial = EldEncoderHealth(address.map { it.toInt() }, 1, false)
    private var health: EldEncoderHealth? = initial
    private var reads = 0
    private val reports = mutableListOf<String>()
    private val plan = EldCodecHookPlan(Native::class.java, EldCodecBoundaryTest.Config::class.java,
        Codec::class.java, Device::class.java)
    private val watchdog = EldFailureWatchdog(plan, { reads++; health }, { reports.add(it) })
    private fun advance(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    private fun begin(streaming: Boolean) {
        watchdog.connected(address)
        watchdog.selected(Native(address), Device())
        watchdog.codec(address, EldCodecIdentity.MODULE_CODEC_ID)
        if (streaming) watchdog.audioChanged(address, true)
        advance(16_000)
    }

    @Test fun missingSampleAfterStartupDoesNotHideFailureOfTheNextEncoder() {
        begin(true)
        val before = reads
        health = null
        advance(500)
        assertEquals(before + 1, reads)
        health = initial.copy(generation = 2)
        advance(500)
        assertEquals(before + 2, reads)
        assertTrue(reports.isEmpty())
        health = initial.copy(generation = 2, failed = true)
        advance(2_000)
        assertTrue(reports.single().endsWith("accepted=true"))
    }

    @Test fun idleAndDisconnectedTargetsDoNotPollForever() {
        begin(false)
        val retired = reads
        advance(2_000)
        assertEquals(retired, reads)
        watchdog.audioChanged(address, true)
        advance(500)
        assertTrue(reads > retired)
        watchdog.disconnected(address)
        health = initial.copy(failed = true)
        val disconnected = reads
        advance(2_000)
        assertEquals(disconnected, reads)
        assertTrue(reports.isEmpty())
    }
}
