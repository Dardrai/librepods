/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NextStemLinkTest {
    @Test fun automaticNeedsAnObservedDropAndNeverCarriesAnAttemptToTheNextControlSocket() {
        var time = 0L
        val link = NextStemLink { time }
        assertNull(link.take(automatic = true))
        link.disconnected(classic = false, automatic = true)
        assertNull(link.take(automatic = true))
        link.disconnected(classic = true, automatic = true)
        time += 86_400_000L
        assertEquals(time + 12_000L, link.take(automatic = true))
        assertNull(link.take(automatic = true))
        link.disconnected(classic = true, automatic = true)
        assertNull(link.take(automatic = false))
        assertNull(link.take(automatic = true))
        link.disconnected(classic = true, automatic = true)
        link.cancel()
        assertNull(link.take(automatic = true))
        link.disconnected(classic = true, automatic = true)
        assertEquals(time + 12_000L, link.take(automatic = true))
    }

    @Test fun onlyOneFullReconnectWithinTheConsentWindowCanUseTheRequest() {
        var time = 20L
        val link = NextStemLink { time }
        link.disconnected(true)
        assertNull(link.take())
        link.arm()
        link.disconnected(false)
        assertNull(link.take())
        link.disconnected(true)
        assertNull(link.take())
        link.arm()
        link.disconnected(true)
        link.cancel()
        assertNull(link.take())
        link.arm()
        link.disconnected(true)
        time += 120_000L
        assertNull(link.take())
        link.arm()
        link.disconnected(true)
        link.disconnected(false)
        assertEquals(time + 120_000L, link.take())
        assertNull(link.take())
    }
}
