package me.kavishdevar.librepods.core.devices

import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.RoutingRequest
import me.kavishdevar.librepods.core.bluetooth.aacp.types.AudioSource
import me.kavishdevar.librepods.core.bluetooth.aacp.types.AudioSourceType
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ConnectedDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioSourceSessionTest {
    private val host = MacAddress("12:34:56:78:9A:BC")
    private val idle = AudioSource(MacAddress("00:00:00:00:00:00"), AudioSourceType.NONE)
    private val media = AudioSource(host, AudioSourceType.MEDIA)
    private val request = RoutingRequest(host, false)
    private val hosts = listOf(ConnectedDevice(host, 0, 0, null))
    private val connected = AppleState(controlSession = 7, connectedDevices = hosts)

    @Test fun cachedOrRetiredAudioCannotBlockAReplacementConnection() {
        for (type in listOf(AudioSourceType.CALL, AudioSourceType.MEDIA)) {
            val live = connected.withAudioRoute(request = request).withAudioRoute(AudioSource(host, type))
            for (reset in listOf(live.scopeAudioRoute(null), live.copy(controlSession = 0).scopeAudioRoute(7),
                live.copy(controlSession = 8).scopeAudioRoute(7))) {
                assertEquals(idle, reset.audioSource)
                assertTrue(reset.connectedDevices.isEmpty())
                assertFalse(reset.remoteMediaActive)
                assertEquals(0L, reset.remoteMediaGeneration)
                assertFalse(reset.withAudioRoute(hosts = hosts).withAudioRoute(media).remoteMediaActive)
            }
        }
    }

    @Test fun eitherOrderConfirmsExactlyOnceAndReleasePreservesTheEdge() {
        val sourceFirst = connected.withAudioRoute(media)
        val requestFirst = connected.withAudioRoute(request = request)
        assertFalse(sourceFirst.remoteMediaActive)
        assertFalse(requestFirst.remoteMediaActive)
        assertTrue(sourceFirst.localControlPermitted)
        assertTrue(requestFirst.localControlPermitted)
        for (active in listOf(sourceFirst.withAudioRoute(request = request), requestFirst.withAudioRoute(media))) {
            val repeated = active.withAudioRoute(media).withAudioRoute(request = request).scopeAudioRoute(7)
            assertTrue(repeated.remoteMediaActive)
            assertFalse(repeated.localControlPermitted)
            assertEquals(1L, repeated.remoteMediaGeneration)
            val released = repeated.withAudioRoute(idle)
            assertFalse(released.remoteMediaActive)
            assertTrue(released.localControlPermitted)
            assertEquals(1L, released.remoteMediaGeneration)
            assertFalse(released.withAudioRoute(media).remoteMediaActive)
            assertEquals(2L, released.withAudioRoute(media).withAudioRoute(request = request).remoteMediaGeneration)
        }
    }

    @Test fun unknownHostMismatchCallAndDepartedHostCannotConfirmOwnership() {
        val foreign = MacAddress("AA:BB:CC:DD:EE:FF")
        val pending = connected.withAudioRoute(request = request)
        assertFalse(connected.withAudioRoute(media).withAudioRoute(request = RoutingRequest(foreign, true)).remoteMediaActive)
        assertFalse(pending.withAudioRoute(media.copy(mac = foreign)).withAudioRoute(media).remoteMediaActive)
        val call = pending.withAudioRoute(AudioSource(host, AudioSourceType.CALL))
        assertEquals(AudioSourceType.CALL, call.audioSource.type)
        assertFalse(call.remoteMediaActive)
        assertFalse(call.localControlPermitted)
        assertFalse(call.withAudioRoute(media).remoteMediaActive)
        val departed = pending.withAudioRoute(media).withAudioRoute(hosts = emptyList())
        assertFalse(departed.remoteMediaActive)
        assertEquals(1L, departed.remoteMediaGeneration)
        assertFalse(departed.withAudioRoute(hosts = hosts).withAudioRoute(request = request).remoteMediaActive)
    }
}
