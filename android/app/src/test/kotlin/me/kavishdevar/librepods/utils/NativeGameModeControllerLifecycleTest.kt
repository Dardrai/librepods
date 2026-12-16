/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.utils

import android.app.Application
import android.bluetooth.BluetoothSocket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.core.bluetooth.aacp.AACPManager
import me.kavishdevar.librepods.core.bluetooth.aacp.ListeningSession
import me.kavishdevar.librepods.core.bluetooth.aacp.MticDiagnosticsArchive
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.devices.AppleDevice
import me.kavishdevar.librepods.core.devices.AppleState
import me.kavishdevar.librepods.core.devices.ConnectionState
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class NativeGameModeControllerLifecycleTest {
    private class Fixture : AutoCloseable {
        val parent = CoroutineScope(SupervisorJob())
        val archive = mock(MticDiagnosticsArchive::class.java).apply {
            `when`(listening).thenReturn(MutableStateFlow(null))
        }
        val device = mock(AppleDevice::class.java).apply {
            `when`(connectionState).thenReturn(MutableStateFlow(ConnectionState.DISCONNECTED))
            `when`(audioDiagnostics).thenReturn(archive)
        }
        val controller = NativeGameModeController(device, parent) { false }
        val runner = ReflectionHelpers.getField<Job>(controller, "runner")
        val wakeup = ReflectionHelpers.getField<Channel<Unit>>(controller, "wakeup")
        val finished = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()

        init {
            runner.invokeOnCompletion { failure.set(it); finished.countDown() }
        }

        fun awaitFinished() = assertTrue("Controller runner did not stop", finished.await(3, TimeUnit.SECONDS))

        override fun close() { controller.close(); parent.cancel() }
    }

    @Test fun closingWakeupDuringRunnerWaitFinishesNormally() {
        Fixture().use { f ->
            // Reproduce cleanup winning the race with the runner's suspended receive.
            f.wakeup.close()
            f.awaitFinished()
            assertNull(f.failure.get())
        }
    }

    @Test fun repeatedCloseAndParentCancellationDoNotThrowFromWakeup() {
        Fixture().use { f ->
            f.parent.cancel()
            f.controller.close()
            f.controller.close()
            f.awaitFinished()
            assertTrue(f.failure.get() == null || f.failure.get() is CancellationException)
            assertFalse(f.controller.state.value.desiredOn)
            assertFalse(f.controller.state.value.active)
        }
    }

    @Test fun queuedWritesRequireUninterruptedLocalControlEvenWithoutRemoteMedia() {
        Fixture().use { f ->
            val socket = mock(BluetoothSocket::class.java)
            val aacp = mock(AACPManager::class.java)
            val states = MutableStateFlow(AppleState(controlSession = 22, owns = false))
            `when`(f.device.macAddress).thenReturn(MacAddress("00:11:22:33:44:55"))
            `when`(f.device.state).thenReturn(states)
            `when`(f.device.aacp).thenReturn(aacp)
            `when`(aacp.captureAudioSocket()).thenReturn(socket)
            `when`(aacp.ownsAudioSocket(socket)).thenReturn(true)
            `when`(f.device.connectionState).thenReturn(MutableStateFlow(ConnectionState.CONNECTED))
            val ports = ReflectionHelpers.getField<NativeGameModePorts>(f.controller, "ports")
            fun capture() = ReflectionHelpers.callInstanceMethod<GameControlOwner?>(f.controller, "captureControl")
            val original = checkNotNull(capture()) // No explicit ownership report yet.
            states.value = states.value.copy(stemPrimaryGeneration = 1)
            assertTrue(ports.owns(original))
            states.value = states.value.copy(liveControlReports = setOf(ControlCommandIdentifier.OWNS_CONNECTION),
                stemOwnerGeneration = 1)
            assertNull(capture())
            assertFalse(ports.owns(original))
            states.value = states.value.copy(owns = true)
            assertFalse(ports.owns(original))
            val fresh = checkNotNull(capture())
            assertTrue(ports.owns(fresh))
            states.value = states.value.copy(remoteMediaGeneration = 1)
            assertFalse(ports.owns(fresh))
        }
    }

    @Test fun microphoneSuspensionPreservesTheGameModeChoiceUntilClose() = runBlocking {
        Fixture().use { f ->
            f.controller.setDesiredOn(true)
            assertTrue(f.controller.suspendForMicrophone())
            assertTrue(f.controller.state.value.desiredOn)
            assertFalse(f.controller.state.value.active)
            f.controller.resumeAfterMicrophone()
            f.controller.close()
            f.controller.setDesiredOn(true)
            assertFalse(f.controller.state.value.desiredOn)
        }
    }

    @Test fun suspensionClearsSenderEvidenceEvenWithoutAnotherPoll() = runBlocking {
        Fixture().use { f ->
            val active = MutableStateFlow<ListeningSession?>(ListeningSession(7, 2, 1, 200, 150))
            `when`(f.archive.listening).thenReturn(active)
            assertTrue(f.controller.suspendForMicrophone())
            verify(f.archive).observeSender(7L, null)
            f.controller.resumeAfterMicrophone()
            active.value = ListeningSession(8, 2, 1, 400, 350)
            f.controller.close()
            verify(f.archive).observeSender(8L, null)
        }
    }
}
