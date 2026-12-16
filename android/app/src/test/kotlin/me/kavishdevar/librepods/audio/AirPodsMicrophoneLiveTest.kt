package me.kavishdevar.librepods.audio

import android.bluetooth.BluetoothSocket
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.kavishdevar.librepods.core.bluetooth.aacp.AACPManager
import org.junit.Assert.*
import org.junit.Test
import org.mockito.Mockito.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class AirPodsMicrophoneLiveTest {
    private class Sink(private val failOnPcm: Boolean = false) : LivePcmConsumer {
        val timestamps = CopyOnWriteArrayList<Long>()
        val samples = CopyOnWriteArrayList<ByteArray>()
        val closed = CountDownLatch(1)
        val closes = AtomicInteger()
        @Volatile var format: PcmFormat? = null
        override fun onFormat(format: PcmFormat) { this.format = format }
        override fun onPcm(bytes: ByteArray, presentationTimeUs: Long) {
            if (failOnPcm) error("consumer failed")
            samples += bytes
            timestamps += presentationTimeUs
        }
        override fun close() { closes.incrementAndGet(); closed.countDown() }
    }

    private class Fixture(realTime: Boolean = true) : AutoCloseable {
        val aacp = mock(AACPManager::class.java)
        val socket = mock(BluetoothSocket::class.java)
        val current = AtomicBoolean(true)
        val time = AtomicLong(1_000_000_000)
        private val startedNs = System.nanoTime()
        private val advancingClock = AtomicBoolean(realTime)
        val callback = AtomicReference<((BluetoothSocket, ByteArray, Long) -> Unit)?>()
        val starts = CountDownLatch(1)
        val startCount = AtomicInteger()
        var synchronousReply = false
        var startSucceeds = true
        val finishes = AtomicInteger()
        val stops = AtomicInteger()
        val stopStarted = CountDownLatch(1)
        val keepPlayback = CopyOnWriteArrayList<Boolean>()
        val recoveryGenerations = CopyOnWriteArrayList<Long>()
        val decoderCloses = AtomicInteger()
        val decoderSetupEntered = CountDownLatch(1)
        @Volatile var decoderSetupGate: CountDownLatch? = null
        @Volatile var decoderSetupFails = false
        var framesAtFinish = 0L
        val decoderEntered = CountDownLatch(1)
        @Volatile var decoderGate: CountDownLatch? = null
        val samples = ByteArray(960) { (it * 17).toByte() }
        val directory = Files.createTempDirectory("librepods-live-test").toFile()
        val recordings = directory.resolve("recordings")
        val microphone: AirPodsMicrophone
        val microphoneRecovery = AtomicReference<(Long) -> Unit>({})
        init {
            `when`(socket.isConnected).thenReturn(true)
            `when`(aacp.captureAudioSocket()).thenReturn(socket)
            `when`(aacp.ownsAudioSocket(socket)).thenAnswer { current.get() }
            `when`(aacp.requestMicrophoneStream(eq(socket), any())).thenAnswer {
                it.getArgument<() -> Unit>(1).invoke()
                if (synchronousReply) packet()
                startCount.incrementAndGet()
                starts.countDown()
                startSucceeds
            }
            `when`(aacp.endMicrophoneStream(socket)).thenAnswer {
                stops.incrementAndGet(); stopStarted.countDown(); true
            }
            doAnswer { callback.set(it.getArgument(0)); null }.`when`(aacp).microphonePacketCallback = any()
            `when`(aacp.microphonePacketCallback).thenAnswer { callback.get() }
            microphone = AirPodsMicrophone(aacp, recordings, { generation ->
                microphoneRecovery.get().invoke(generation)
            }, { onFormat, onPcm ->
                decoderSetupEntered.countDown()
                decoderSetupGate?.let { check(it.await(2, TimeUnit.SECONDS)) }
                check(!decoderSetupFails) { "decoder setup failed" }
                object : MicrophoneDecoder {
                override var decodedFrames = 0L
                override fun decode(unit: ByteArray, shouldStop: () -> Boolean) {
                    decoderEntered.countDown()
                    decoderGate?.let { check(it.await(2, TimeUnit.SECONDS)) }
                    if (shouldStop()) return
                    if (decodedFrames == 0L) onFormat(PcmFormat(64_000, 1))
                    val timestamp = AirPodsMicrophoneClock.presentationTimeUs(decodedFrames)
                    decodedFrames += 480
                    onPcm(samples.copyOf(), timestamp)
                }
                override fun drain() = Unit
                override fun finish(shouldStop: () -> Boolean) {
                    finishes.incrementAndGet()
                    decodedFrames += framesAtFinish
                }
                override fun close() { decoderCloses.incrementAndGet() }
            } }, { time.get() + if (advancingClock.get()) System.nanoTime() - startedNs else 0L })
            microphoneRecovery.set { generation ->
                recoveryGenerations += generation
                keepPlayback += microphone.canKeepPlayback(generation)
                microphone.completeRecovery(generation, true)
            }
        }
        fun packet(secondsLater: Long = 0, source: BluetoothSocket = socket, accessUnits: Int = 1,
                   readAtNanos: Long? = null) {
            time.addAndGet(secondsLater * 1_000_000_000)
            val bytes = ByteArray(22 + accessUnits * 6)
            byteArrayOf(4, 0, 4, 0, 0x58, 0, 1, 0).copyInto(bytes)
            repeat(accessUnits) {
                bytes[26 + it * 6] = 1
                bytes[27 + it * 6] = 42
            }
            callback.get()!!.invoke(source, bytes, readAtNanos ?: time.get())
        }
        fun awaitFinished() = await { microphone.state.value.phase in listOf(MicrophonePhase.IDLE, MicrophonePhase.ERROR) &&
            microphone.transportFor(microphone.state.value.generation) == null }
        override fun close() {
            decoderSetupGate?.countDown()
            decoderGate?.countDown()
            advancingClock.set(true)
            microphone.close()
            time.addAndGet(10_000_000_000)
            awaitFinished()
            directory.deleteRecursively()
        }
    }

    @Test fun terminalStateAllowsImmediateReceiptAndRestartEvenFromAnInlineCollector() = runBlocking {
        Fixture().use { f ->
            val first = Sink()
            val next = Sink()
            assertTrue(f.microphone.startLive(first))
            assertTrue(f.starts.await(1, TimeUnit.SECONDS))
            val restart = async(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
                f.microphone.state.first { it.phase == MicrophonePhase.IDLE }
                val receipt = f.microphone.takeQuietLiveStop(first)
                receipt to f.microphone.startLive(next)
            }
            f.microphone.stop()
            assertEquals(true to true, withTimeout(3_000) { restart.await() })
            await { f.startCount.get() == 2 }
            f.packet()
            await { next.samples.size == 1 }
            f.microphone.stop()
            f.awaitFinished()
            assertEquals(2L, f.microphone.state.value.generation)
        }
    }

    @Test fun liveCaptureHasNoFileOrSixtySecondLimitAndKeepsPhysicalClockAndGain() {
        Fixture().use { fixture ->
            val sink = Sink()
            assertTrue(fixture.microphone.startLive(sink))
            assertTrue(fixture.starts.await(1, TimeUnit.SECONDS))
            repeat(62) { index ->
                fixture.packet(1)
                await { sink.timestamps.size == index + 1 }
            }
            assertEquals(MicrophonePhase.CAPTURING, fixture.microphone.state.value.phase)
            assertEquals(PcmFormat(64_000, 1), sink.format)
            assertEquals((0 until 62).map { it * 7_500L }, sink.timestamps.toList())
            sink.samples.forEach { assertArrayEquals(fixture.samples, it) }
            assertFalse(fixture.recordings.exists())
            assertNull(fixture.microphone.state.value.file)
            fixture.microphone.stop()
            fixture.awaitFinished()
            assertTrue(sink.closed.await(1, TimeUnit.SECONDS))
            assertEquals(1, sink.closes.get())
            assertEquals(1, fixture.stops.get())
            assertEquals(1, fixture.decoderCloses.get())
            assertEquals(MicrophonePhase.IDLE, fixture.microphone.state.value.phase)
            assertEquals(listOf(true), fixture.keepPlayback.toList())
            assertFalse(fixture.microphone.canKeepPlayback(fixture.recoveryGenerations.single()))
            val timing = checkNotNull(fixture.microphone.timing.value)
            assertEquals(62L, timing.packets)
            assertEquals(61L, timing.acrossPackets.repeats)
            assertEquals(0L, timing.withinPacket.count)
            fixture.microphone.onDisconnected()
            assertNull(fixture.microphone.timing.value)
        }
    }

    @Test fun recorderStillCreatesPcmWaveAndStopsAfterSixtySeconds() {
        Fixture(realTime = false).use { fixture ->
            assertTrue(fixture.microphone.start())
            assertTrue(fixture.starts.await(1, TimeUnit.SECONDS))
            repeat(60) { index ->
                // All PCM arrives before the wall deadline; clock expiry is a separate event.
                fixture.packet(if (index < 59) 1 else 0)
                await { fixture.microphone.state.value.decodedFrames == (index + 1) * 480L }
            }
            assertEquals(MicrophonePhase.CAPTURING, fixture.microphone.state.value.phase)
            fixture.time.addAndGet(1_000_000_000)
            assertTrue(fixture.stopStarted.await(1, TimeUnit.SECONDS))
            await { fixture.decoderCloses.get() == 1 }
            assertEquals(MicrophonePhase.STOPPING, fixture.microphone.state.value.phase)
            fixture.time.addAndGet(500_000_000)
            fixture.awaitFinished()
            assertEquals(MicrophonePhase.IDLE, fixture.microphone.state.value.phase)
            assertEquals(60_000L, fixture.microphone.state.value.wallDurationMs)
            val file = checkNotNull(fixture.microphone.state.value.file)
            assertTrue(file.exists())
            val bytes = file.readBytes()
            assertEquals("RIFF", bytes.copyOfRange(0, 4).toString(Charsets.US_ASCII))
            assertEquals(64_000, ByteBuffer.wrap(bytes, 24, 4).order(ByteOrder.LITTLE_ENDIAN).int)
            assertEquals(44 + 60 * 960, bytes.size)
            assertArrayEquals(fixture.samples, bytes.copyOfRange(44, 44 + 960))
            assertEquals(1, fixture.stops.get())
            assertEquals(listOf(false), fixture.keepPlayback.toList())
        }
    }

    @Test fun delayedRecorderDrainsOnlyTheSevenPacketsAcceptedBeforeStop() {
        Fixture().use { f ->
            f.decoderGate = CountDownLatch(1)
            assertTrue(f.microphone.start())
            assertTrue(f.starts.await(1, TimeUnit.SECONDS))
            repeat(7) { f.packet(accessUnits = 2) }
            assertTrue(f.decoderEntered.await(1, TimeUnit.SECONDS))
            f.microphone.stop()
            f.packet(accessUnits = 2)
            f.decoderGate!!.countDown()
            f.awaitFinished()
            val result = f.microphone.state.value
            assertEquals(MicrophonePhase.IDLE, result.phase)
            assertEquals(1, f.finishes.get())
            assertEquals(105L, result.pcmDurationMs)
            assertEquals(44 + 6720 * 2L, checkNotNull(result.file).length())
        }
    }

    @Test fun recordingRequiresExactlyTheSubmittedFrameCountAtEos() {
        for (error in listOf(-1L, 1L)) Fixture().use { f ->
            f.framesAtFinish = error
            assertTrue(f.microphone.start())
            assertTrue(f.starts.await(1, TimeUnit.SECONDS))
            f.packet()
            await { f.microphone.state.value.decodedFrames == 480L }
            f.microphone.stop()
            f.awaitFinished()
            assertEquals(MicrophonePhase.ERROR, f.microphone.state.value.phase)
            assertTrue(f.microphone.state.value.message.contains("incomplete"))
        }
    }

    @Test fun recorderTimeoutOrRevocationDoesNotWriteLateAudioOrClaimSuccess() {
        for (revoke in listOf(false, true)) Fixture().use { f ->
            f.decoderGate = CountDownLatch(1)
            assertTrue(f.microphone.start())
            assertTrue(f.starts.await(1, TimeUnit.SECONDS))
            f.packet()
            assertTrue(f.decoderEntered.await(1, TimeUnit.SECONDS))
            f.microphone.stop()
            if (revoke) f.microphone.onPermissionRevoked() else f.time.addAndGet(600_000_000L)
            f.decoderGate!!.countDown()
            f.awaitFinished()
            assertEquals(0, f.finishes.get())
            assertEquals(MicrophonePhase.ERROR, f.microphone.state.value.phase)
            assertTrue(f.microphone.state.value.message.contains(if (revoke) "access" else "incomplete"))
            assertNull(f.microphone.state.value.file)
        }
    }

    @Test fun newRecordingIgnoresOldDataBeforeStartButKeepsAnImmediateReply() {
        Fixture().use { f ->
            assertTrue(f.microphone.start())
            assertTrue(f.starts.await(1, TimeUnit.SECONDS))
            f.packet(accessUnits = 2)
            await { f.microphone.state.value.decodedFrames == 960L }
            f.time.addAndGet(610_000_000L)
            f.microphone.stop()
            f.awaitFinished()
            f.synchronousReply = true
            f.decoderSetupGate = CountDownLatch(1)
            assertTrue(f.microphone.start())
            f.packet(accessUnits = 2)
            f.decoderSetupGate!!.countDown()
            await { f.microphone.state.value.decodedFrames >= 480L }
            f.microphone.stop()
            f.awaitFinished()
            assertEquals(480L, f.microphone.state.value.decodedFrames)
            assertEquals(44 + 960L, checkNotNull(f.microphone.state.value.file).length())
        }
    }

    @Test fun failedStartDiscardsEvenAnImmediateReply() {
        Fixture().use { f ->
            f.synchronousReply = true
            f.startSucceeds = false
            assertTrue(f.microphone.start())
            f.awaitFinished()
            assertEquals(MicrophonePhase.ERROR, f.microphone.state.value.phase)
            assertEquals(1, f.stops.get())
            assertNull(f.microphone.state.value.file)
        }
    }

    @Test fun disconnectedRetryDoesNotInventANewCallInputGeneration() {
        Fixture().use { f ->
            f.decoderSetupFails = true
            assertTrue(f.microphone.startLive(Sink()))
            f.awaitFinished()
            val previous = f.microphone.state.value.generation
            assertTrue(previous > 0)
            `when`(f.socket.isConnected).thenReturn(false)
            val rejected = Sink()
            assertFalse(f.microphone.startLive(rejected))
            assertEquals(MicrophonePhase.ERROR, f.microphone.state.value.phase)
            assertEquals(previous, f.microphone.state.value.generation)
            assertEquals(0, rejected.closes.get())
            assertEquals(0, f.startCount.get())
            rejected.close()
        }
    }

    @Test fun liveDeliveryWaitsThroughDecoderSetupButOnlyAcceptsPacketsFromStart() {
        Fixture().use { f ->
            val sink = Sink()
            f.synchronousReply = true
            f.decoderSetupGate = CountDownLatch(1)
            assertTrue(f.microphone.startLive(sink))
            assertTrue(f.decoderSetupEntered.await(1, TimeUnit.SECONDS))
            f.packet(accessUnits = 2)
            assertFalse(sink.closed.await(50, TimeUnit.MILLISECONDS))
            assertEquals(0L, f.microphone.receivedFrameFloor(sink))
            f.decoderSetupGate!!.countDown()
            await { sink.samples.isNotEmpty() }
            assertEquals(480L, f.microphone.receivedFrameFloor(sink))
            f.microphone.stop()
            f.awaitFinished()
            assertEquals(0, f.finishes.get())
        }
    }

    @Test fun sinkFailureStopsUplinkRecoversPlaybackAndDoesNotCreateRecording() {
        Fixture().use { fixture ->
            val sink = Sink(failOnPcm = true)
            assertTrue(fixture.microphone.startLive(sink))
            assertTrue(fixture.starts.await(1, TimeUnit.SECONDS))
            fixture.packet()
            fixture.awaitFinished()
            assertEquals(MicrophonePhase.ERROR, fixture.microphone.state.value.phase)
            assertTrue(fixture.microphone.state.value.message.contains("consumer failed"))
            assertEquals(1, fixture.stops.get())
            assertEquals(1, fixture.decoderCloses.get())
            assertTrue(sink.closed.await(1, TimeUnit.SECONDS))
            assertEquals(1, sink.closes.get())
            assertFalse(fixture.recordings.exists())
            assertEquals(listOf(false), fixture.keepPlayback.toList())
        }
    }

    @Test fun stopWithoutPcmClosesSinkAndRejectedStartsRetainCallerOwnership() {
        Fixture().use { fixture ->
            val sink = Sink()
            assertTrue(fixture.microphone.startLive(sink))
            assertTrue(fixture.starts.await(1, TimeUnit.SECONDS))
            val rejected = Sink()
            assertFalse(fixture.microphone.startLive(rejected))
            assertEquals(0, rejected.closes.get())
            fixture.microphone.stop()
            fixture.awaitFinished()
            assertTrue(sink.closed.await(1, TimeUnit.SECONDS))
            assertEquals(1, sink.closes.get())
            assertFalse(fixture.recordings.exists())
            rejected.close()
        }
    }

    @Test fun completedFailedConsumerCanRetryWithFreshSessionAndSinkOwnership() {
        Fixture().use { fixture ->
            val failed = Sink(failOnPcm = true)
            assertTrue(fixture.microphone.startLive(failed))
            assertTrue(fixture.starts.await(1, TimeUnit.SECONDS))
            fixture.packet()
            fixture.awaitFinished()
            val previous = fixture.microphone.state.value.generation
            assertEquals(MicrophonePhase.ERROR, fixture.microphone.state.value.phase)
            assertNull(fixture.microphone.transportFor(previous))
            val replacement = Sink()
            assertTrue(fixture.microphone.startLive(replacement))
            assertNull(fixture.microphone.timing.value)
            await { fixture.startCount.get() == 2 }
            fixture.packet()
            await { replacement.samples.size == 1 }
            assertEquals(previous + 1, fixture.microphone.state.value.generation)
            assertFalse(fixture.microphone.ownsLiveConsumer(failed))
            assertTrue(fixture.microphone.ownsLiveConsumer(replacement))
            assertEquals(1, failed.closes.get())
            fixture.microphone.stop()
            fixture.awaitFinished()
            assertEquals(1, replacement.closes.get())
            assertEquals(1L, fixture.microphone.timing.value?.packets)
            assertNull(fixture.microphone.timing.value?.longestInterval)
            assertFalse(fixture.recordings.exists())
        }
    }

    @Test fun staleSocketCannotFeedCurrentCaptureAndRevocationStopsDelivery() {
        Fixture().use { fixture ->
            val sink = Sink()
            assertTrue(fixture.microphone.startLive(sink))
            assertTrue(fixture.starts.await(1, TimeUnit.SECONDS))
            fixture.packet(source = mock(BluetoothSocket::class.java))
            fixture.packet()
            await { sink.timestamps.size == 1 }
            fixture.microphone.onPermissionRevoked()
            fixture.packet()
            fixture.awaitFinished()
            assertEquals(1, sink.timestamps.size)
            assertEquals(MicrophonePhase.ERROR, fixture.microphone.state.value.phase)
            assertTrue(fixture.microphone.state.value.message.contains("access"))
            assertNull(fixture.microphone.timing.value)
            assertFalse(fixture.recordings.exists())
            assertTrue(sink.closed.await(1, TimeUnit.SECONDS))
            assertEquals(listOf(false), fixture.keepPlayback.toList())
        }
    }

    @Test fun disposalStopsAnActiveUplinkWithoutStartingPlaybackRecovery() {
        Fixture().use { f ->
            val sink = Sink()
            f.microphoneRecovery.set { generation -> f.recoveryGenerations += generation }
            assertTrue(f.microphone.startLive(sink))
            assertTrue(f.starts.await(1, TimeUnit.SECONDS))
            f.microphone.close()
            f.awaitFinished()
            await { f.callback.get() == null }
            assertTrue(f.recoveryGenerations.isEmpty())
            assertEquals(1, f.stops.get())
            assertEquals(1, f.decoderCloses.get())
            assertTrue(sink.closed.await(1, TimeUnit.SECONDS))
            assertEquals(1, sink.closes.get())
            assertFalse(f.microphone.takeQuietLiveStop(sink))
        }
    }

    @Test fun disposalDuringRecoveryDoesNotWaitForACancelledPlaybackOwner() {
        Fixture().use { f ->
            val sink = Sink()
            val recovering = CountDownLatch(1)
            f.microphoneRecovery.set { recovering.countDown() } // The controller scope cannot reply after close.
            assertTrue(f.microphone.startLive(sink))
            assertTrue(f.starts.await(1, TimeUnit.SECONDS))
            f.microphone.stop()
            assertTrue(recovering.await(2, TimeUnit.SECONDS))
            assertEquals(MicrophonePhase.RECOVERING, f.microphone.state.value.phase)
            f.microphone.close()
            f.awaitFinished()
            await { f.callback.get() == null }
            assertEquals(1, f.stops.get())
            assertEquals(MicrophonePhase.IDLE, f.microphone.state.value.phase)
            assertFalse(f.microphone.takeQuietLiveStop(sink))
        }
    }

    @Test fun liveStopNeedsQuietAfterTheStopWriteEvenIfLastPacketIsOld() {
        Fixture(realTime = false).use { fixture ->
            assertTrue(fixture.microphone.startLive(Sink()))
            assertTrue(fixture.starts.await(1, TimeUnit.SECONDS))
            fixture.time.addAndGet(600_000_000)
            fixture.microphone.stop()
            assertTrue(fixture.stopStarted.await(1, TimeUnit.SECONDS))
            Thread.sleep(60)
            assertEquals(MicrophonePhase.STOPPING, fixture.microphone.state.value.phase)
            assertTrue(fixture.keepPlayback.isEmpty())
            assertFalse(fixture.microphone.canKeepPlayback(fixture.microphone.state.value.generation))
            fixture.time.addAndGet(499_000_000)
            Thread.sleep(60)
            assertEquals(MicrophonePhase.STOPPING, fixture.microphone.state.value.phase)
            assertTrue(fixture.keepPlayback.isEmpty())
            fixture.time.addAndGet(1_000_000)
            fixture.awaitFinished()
            assertEquals(listOf(true), fixture.keepPlayback.toList())
        }
    }

    @Test fun failedStopRetainsConservativeRecovery() {
        Fixture().use { fixture ->
            `when`(fixture.aacp.endMicrophoneStream(fixture.socket)).thenReturn(false)
            val sink = Sink()
            fixture.microphoneRecovery.set { generation ->
                assertFalse(fixture.microphone.completeCallStopRecovery(generation, sink))
                fixture.keepPlayback += fixture.microphone.canKeepPlayback(generation)
                fixture.microphone.completeRecovery(generation, true)
            }
            assertTrue(fixture.microphone.startLive(sink))
            assertTrue(fixture.starts.await(1, TimeUnit.SECONDS))
            fixture.microphone.stop()
            fixture.awaitFinished()
            verify(fixture.aacp, times(2)).endMicrophoneStream(fixture.socket)
            assertEquals(listOf(false), fixture.keepPlayback.toList())
            assertEquals(MicrophonePhase.ERROR, fixture.microphone.state.value.phase)
            assertFalse(fixture.microphone.takeQuietLiveStop(sink))
        }
    }

    @Test fun quietCallStopNeedsExactConsumerAndGenerationAndProducesOneReceipt() {
        Fixture().use { fixture ->
            val sink = Sink()
            val other = Sink()
            fixture.microphoneRecovery.set { generation ->
                assertFalse(fixture.microphone.completeCallStopRecovery(generation + 1, sink))
                assertFalse(fixture.microphone.completeCallStopRecovery(generation, other))
                assertTrue(fixture.microphone.completeCallStopRecovery(generation, sink))
            }
            assertTrue(fixture.microphone.startLive(sink))
            assertTrue(fixture.starts.await(1, TimeUnit.SECONDS))
            assertFalse(fixture.microphone.completeCallStopRecovery(fixture.microphone.state.value.generation, sink))
            assertFalse(fixture.microphone.takeQuietLiveStop(sink))
            fixture.microphone.stop()
            fixture.awaitFinished()
            assertEquals(MicrophonePhase.IDLE, fixture.microphone.state.value.phase)
            assertFalse(fixture.microphone.takeQuietLiveStop(other))
            assertTrue(fixture.microphone.takeQuietLiveStop(sink))
            assertFalse(fixture.microphone.takeQuietLiveStop(sink))
        }
    }

    @Test fun captureFailureStillAllowsVerifiedCallStopWithoutHidingTheError() {
        Fixture().use { fixture ->
            val sink = Sink(failOnPcm = true)
            fixture.microphoneRecovery.set { generation ->
                assertFalse(fixture.microphone.canKeepPlayback(generation))
                assertTrue(fixture.microphone.completeCallStopRecovery(generation, sink))
            }
            assertTrue(fixture.microphone.startLive(sink))
            assertTrue(fixture.starts.await(1, TimeUnit.SECONDS))
            fixture.packet()
            fixture.awaitFinished()
            assertEquals(MicrophonePhase.ERROR, fixture.microphone.state.value.phase)
            assertTrue(fixture.microphone.state.value.message.contains("consumer failed"))
            assertTrue(fixture.microphone.takeQuietLiveStop(sink))
        }
    }

    @Test fun quietStopReceiptDoesNotClaimNativePlaybackRecoverySucceeded() {
        Fixture().use { fixture ->
            val sink = Sink()
            fixture.microphoneRecovery.set { generation -> fixture.microphone.completeRecovery(generation, false) }
            assertTrue(fixture.microphone.startLive(sink))
            assertTrue(fixture.starts.await(1, TimeUnit.SECONDS))
            fixture.microphone.stop()
            fixture.awaitFinished()
            assertEquals(MicrophonePhase.ERROR, fixture.microphone.state.value.phase)
            assertTrue(fixture.microphone.state.value.message.contains("recovery"))
            assertTrue(fixture.microphone.takeQuietLiveStop(sink))
        }
    }

    @Test fun lateAudioReplacedSocketAndDisposalInvalidateRetiredQuietProof() {
        for (invalidate in listOf<(Fixture) -> Unit>(
            { it.packet() }, { it.current.set(false) }, { it.microphone.close() }, { it.microphone.onDisconnected() })) {
            Fixture().use { fixture ->
                val sink = Sink()
                assertTrue(fixture.microphone.startLive(sink))
                assertTrue(fixture.starts.await(1, TimeUnit.SECONDS))
                fixture.microphone.stop()
                fixture.awaitFinished()
                invalidate(fixture)
                assertFalse(fixture.microphone.takeQuietLiveStop(sink))
            }
        }
    }

    @Test fun aNewAcceptedSessionCannotInheritOrExposeAnOlderQuietReceipt() {
        Fixture().use { fixture ->
            val old = Sink()
            val replacement = Sink()
            assertTrue(fixture.microphone.startLive(old))
            assertTrue(fixture.starts.await(1, TimeUnit.SECONDS))
            fixture.microphone.stop()
            fixture.awaitFinished()
            assertTrue(fixture.microphone.startLive(replacement))
            assertFalse(fixture.microphone.takeQuietLiveStop(old))
            assertFalse(fixture.microphone.takeQuietLiveStop(replacement))
            await { fixture.startCount.get() == 2 }
            fixture.packet()
            await { replacement.samples.size == 1 }
            fixture.microphone.stop()
            fixture.awaitFinished()
            assertFalse(fixture.microphone.takeQuietLiveStop(old))
            assertTrue(fixture.microphone.takeQuietLiveStop(replacement))
        }
    }

    @Test fun cancelledDecoderSetupCanProveThatItsExactSessionNeverStartedTheUplink() {
        Fixture().use { fixture ->
            val sink = Sink()
            val gate = CountDownLatch(1)
            fixture.decoderSetupGate = gate
            assertTrue(fixture.microphone.startLive(sink))
            assertTrue(fixture.decoderSetupEntered.await(1, TimeUnit.SECONDS))
            fixture.microphone.stop()
            gate.countDown()
            fixture.awaitFinished()
            verify(fixture.aacp, never()).requestMicrophoneStream(eq(fixture.socket), any())
            verify(fixture.aacp, never()).endMicrophoneStream(fixture.socket)
            assertTrue(fixture.microphone.takeQuietLiveStop(sink))
            assertFalse(fixture.microphone.takeQuietLiveStop(sink))
        }
    }

    @Test fun failedDecoderSetupProvesNoStartOnlyWhenNoMicrophoneAudioWasObserved() {
        for (audioArrived in listOf(false, true)) {
            Fixture().use { fixture ->
                val sink = Sink()
                val gate = CountDownLatch(1)
                fixture.decoderSetupGate = gate
                fixture.decoderSetupFails = true
                assertTrue(fixture.microphone.startLive(sink))
                assertTrue(fixture.decoderSetupEntered.await(1, TimeUnit.SECONDS))
                if (audioArrived) fixture.packet()
                gate.countDown()
                fixture.awaitFinished()
                assertEquals(MicrophonePhase.ERROR, fixture.microphone.state.value.phase)
                verify(fixture.aacp, never()).requestMicrophoneStream(eq(fixture.socket), any())
                verify(fixture.aacp, never()).endMicrophoneStream(fixture.socket)
                assertEquals(!audioArrived, fixture.microphone.takeQuietLiveStop(sink))
            }
        }
    }

    @Test fun latePacketAndReplacedSocketRevokeLiveKeepPermission() {
        Fixture().use { fixture ->
            val verified = CountDownLatch(1)
            val checks = CopyOnWriteArrayList<Boolean>()
            fixture.microphoneRecovery.set { generation ->
                fixture.recoveryGenerations += generation
                checks += fixture.microphone.canKeepPlayback(generation)
                checks += fixture.microphone.canKeepPlayback(generation + 1)
                fixture.packet()
                checks += fixture.microphone.canKeepPlayback(generation)
                fixture.time.addAndGet(600_000_000)
                checks += fixture.microphone.canKeepPlayback(generation)
                fixture.current.set(false)
                checks += fixture.microphone.canKeepPlayback(generation)
                fixture.microphone.completeRecovery(generation, true)
                verified.countDown()
            }
            assertTrue(fixture.microphone.startLive(Sink()))
            assertTrue(fixture.starts.await(1, TimeUnit.SECONDS))
            fixture.microphone.stop()
            assertTrue(verified.await(2, TimeUnit.SECONDS))
            fixture.awaitFinished()
            assertEquals(listOf(true, false, false, true, false), checks.toList())
            assertFalse(fixture.microphone.canKeepPlayback(fixture.recoveryGenerations.single()))
        }
    }

    @Test fun receivedFrameFloorIncludesUndecodedAndQueuedAccessUnitsForOnlyTheCurrentConsumer() {
        Fixture().use { fixture ->
            val sink = Sink()
            val other = Sink()
            val gate = CountDownLatch(1)
            fixture.decoderGate = gate
            assertTrue(fixture.microphone.startLive(sink))
            assertTrue(fixture.starts.await(1, TimeUnit.SECONDS))
            assertEquals(0L, fixture.microphone.receivedFrameFloor(sink))
            assertNull(fixture.microphone.receivedFrameFloor(other))
            fixture.packet(accessUnits = 3)
            assertTrue(fixture.decoderEntered.await(1, TimeUnit.SECONDS))
            fixture.packet(accessUnits = 2)
            fixture.packet(source = mock(BluetoothSocket::class.java), accessUnits = 4)
            assertEquals(0L, fixture.microphone.state.value.decodedFrames)
            assertTrue(sink.samples.isEmpty())
            assertEquals(2_400L, fixture.microphone.receivedFrameFloor(sink))
            gate.countDown()
            await { sink.samples.size == 5 }
            assertEquals((0 until 5).map { it * 7_500L }, sink.timestamps.toList())
            assertEquals(2_400L, fixture.microphone.receivedFrameFloor(sink))
            fixture.microphone.stop()
            assertNull(fixture.microphone.receivedFrameFloor(sink))
            fixture.awaitFinished()
            assertTrue(fixture.microphone.startLive(other))
            assertNull(fixture.microphone.receivedFrameFloor(sink))
            assertEquals(0L, fixture.microphone.receivedFrameFloor(other))
            fixture.current.set(false)
            assertNull(fixture.microphone.receivedFrameFloor(other))
            fixture.microphone.onDisconnected()
            fixture.awaitFinished()
        }
    }

    @Test fun delayedSocketDispatchCannotRetagSpeechReadBeforeUnmute() {
        Fixture().use { f ->
            val sink = Sink()
            val consumer = CallPcmConsumer(sink, f.time::get) {}
            consumer.updateEpoch(1, true, 0)
            assertTrue(f.microphone.startLive(consumer))
            assertTrue(f.starts.await(1, TimeUnit.SECONDS))
            val readBeforeUnmute = f.time.incrementAndGet()
            f.time.incrementAndGet()
            consumer.updateEpoch(2, false, checkNotNull(f.microphone.receivedFrameFloor(consumer)))
            f.packet(accessUnits = 3, readAtNanos = readBeforeUnmute)
            f.packet() // Same instant as the edge. Only strictly newer reads are safe.
            f.time.incrementAndGet()
            f.packet()
            await { sink.samples.isNotEmpty() }
            val frame = ByteBuffer.wrap(sink.samples.single()).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(2L, frame.getLong(16))
            assertEquals(1_920L, frame.getLong(24))
        }
    }

    @Test fun packetAdmittedAfterFloorSnapshotCannotCrossAnEpochChange() {
        Fixture().use { f ->
            val sink = Sink()
            val consumer = CallPcmConsumer(sink, f.time::get) {}
            consumer.updateEpoch(1, false, 0)
            val gate = CountDownLatch(1)
            f.decoderGate = gate
            assertTrue(f.microphone.startLive(consumer))
            assertTrue(f.starts.await(1, TimeUnit.SECONDS))
            val snapshot = checkNotNull(f.microphone.receivedFrameFloor(consumer))
            f.time.incrementAndGet()
            f.packet(accessUnits = 3)
            assertTrue(f.decoderEntered.await(1, TimeUnit.SECONDS))
            f.time.incrementAndGet()
            consumer.updateEpoch(3, false, snapshot)
            gate.countDown()
            f.time.incrementAndGet()
            f.packet()
            await { sink.samples.isNotEmpty() }
            val frame = ByteBuffer.wrap(sink.samples.single()).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(3L, frame.getLong(16))
            assertEquals(1_440L, frame.getLong(24))
        }
    }

    @Test fun invalidAudioCannotAdvanceOrExposeTheLiveFrameFloor() {
        Fixture().use { fixture ->
            val sink = Sink()
            assertTrue(fixture.microphone.startLive(sink))
            assertTrue(fixture.starts.await(1, TimeUnit.SECONDS))
            val malformed = ByteArray(28)
            byteArrayOf(4, 0, 4, 0, 0x58, 0, 1, 0).copyInto(malformed)
            malformed[26] = 2
            fixture.callback.get()!!.invoke(fixture.socket, malformed, fixture.time.get())
            assertNull(fixture.microphone.receivedFrameFloor(sink))
            fixture.awaitFinished()
            assertEquals(MicrophonePhase.ERROR, fixture.microphone.state.value.phase)
            assertTrue(sink.samples.isEmpty())
        }
    }

    companion object {
        private fun await(predicate: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (!predicate() && System.nanoTime() < deadline) Thread.sleep(2)
            assertTrue("Timed out waiting for capture state", predicate())
        }
    }
}
