/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.data

import android.app.Application
import android.bluetooth.BluetoothSocket
import java.nio.ByteBuffer
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import me.kavishdevar.librepods.core.bluetooth.aacp.FirmwareOperation
import me.kavishdevar.librepods.core.bluetooth.aacp.FirmwareUpdateController
import me.kavishdevar.librepods.core.bluetooth.aacp.FirmwareUpdateHistory
import me.kavishdevar.librepods.core.devices.FirmwareAsset
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [37], application = Application::class)
class FirmwareUpdateControllerTest {
    @Test fun caseAnnouncementDuringSigningCheckStaysOnTheDiscoverySocket() {
        // Hold the install coroutine so the announcement arrives in the observed transition.
        val pending = ArrayDeque<Runnable>()
        val dispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) { pending.addLast(block) }
        }
        val scope = CoroutineScope(Job() + dispatcher)
        val history = FirmwareUpdateHistory(RuntimeEnvironment.getApplication(), "00:11:22:33:44:55")
        val socket = mock(BluetoothSocket::class.java)
        val other = mock(BluetoothSocket::class.java)
        val writes = mutableListOf<ByteArray>()
        val controller = FirmwareUpdateController(history, { owner, packet, validate ->
            assertSame(socket, owner)
            validate()
            writes.add(packet)
        })
        val asset = FirmwareAsset("A3064", "9B47", "", 0, "", null)
        val reachable = byteArrayOf(4, 0, 4, 0, 0x4f, 0, 8, 0, 0, 0x17, 0, 2, 0, 1, 0, 1)
        try {
            assertTrue(controller.begin(socket, null, scope))
            while (pending.isNotEmpty()) pending.removeFirst().run()
            writes.clear()
            assertFalse(controller.begin(other, asset, scope, caseOnly = true))
            assertTrue(controller.begin(socket, asset, scope, caseOnly = true))
            assertEquals(FirmwareOperation.CHECKING_SIGNING, controller.operation.value)
            assertFalse(controller.begin(socket, asset, scope, caseOnly = true))
            controller.feed(other, reachable)
            assertTrue(writes.isEmpty())
            controller.feed(socket, reachable)
            assertEquals(listOf(0x18, 0x1b), writes.map { ByteBuffer.wrap(it).getShort(8).toInt() })
            assertEquals(1, ByteBuffer.wrap(writes.last()).getShort(14).toInt())
            assertEquals(0, ByteBuffer.wrap(writes.last()).getShort(16).toInt())
            controller.disconnected()
            writes.clear()
            controller.feed(socket, reachable)
            assertTrue(writes.isEmpty())
            assertEquals(FirmwareOperation.INTERRUPTED, controller.operation.value)
        } finally {
            controller.disconnected()
            scope.cancel()
            while (pending.isNotEmpty()) pending.removeFirst().run()
        }
    }
}
