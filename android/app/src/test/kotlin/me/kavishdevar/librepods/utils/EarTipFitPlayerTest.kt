/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.utils

import android.media.AudioDeviceInfo
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.kavishdevar.librepods.utils.EarTipFitPlayer.Outcome
import org.junit.Assert.*
import org.junit.Test

class EarTipFitPlayerTest {
    @Test fun onlyExactA2dpPair() {
        val address = "12:34:56:78:9A:BC"
        val a2dp = AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
        assertTrue(EarTipFitPlayer.expectedRoute(a2dp, address.lowercase(), address))
        assertFalse(EarTipFitPlayer.expectedRoute(a2dp, "12:34:56:78:9A:BD", address))
        assertFalse(EarTipFitPlayer.expectedRoute(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, address, address))
        for (invalid in listOf("", "02:00:00:00:00:00", "00:00:00:00:00:00", "ZZ:ZZ:ZZ:ZZ:ZZ:ZZ")) {
            assertFalse(EarTipFitPlayer.expectedRoute(a2dp, invalid, invalid))
        }
    }

    @Test fun headerAloneCannotAuthorizePlayback() {
        val bytes = ByteBuffer.allocate(3_950_534).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0x46464952).putInt(capacity() - 8).putInt(0x45564157)
            putInt(0x20746d66).putInt(16).putShort(1).putShort(2)
            putInt(44_100).putInt(176_400).putShort(4).putShort(16)
            putInt(0x61746164).putInt(3_941_492)
        }.array()
        assertEquals(44, EarTipFitPlayer.pcmOffset(bytes))
        assertNull(EarTipFitPlayer.validatedClip(bytes))
        assertNull(EarTipFitPlayer.pcmOffset(bytes.copyOf(43)))
        for (i in 0..43) {
            val original = bytes[i]
            bytes[i] = (original.toInt() xor 1).toByte()
            assertNull(EarTipFitPlayer.pcmOffset(bytes))
            bytes[i] = original
        }
    }

    @Test fun clipIsAttenuatedAndBothChannelsRampTogether() {
        val pcm = ShortArray(2400) { if (it % 2 == 0) Short.MIN_VALUE else Short.MAX_VALUE }
        EarTipFitPlayer.attenuate(pcm)
        assertTrue(pcm.all { it.toInt() in -4096..4095 })
        assertEquals(-4096, pcm[1200].toInt())
        assertEquals(4095, pcm[1201].toInt())
        assertEquals(pcm[0], pcm[2398])
        assertEquals(pcm[1], pcm[2399])
        assertTrue(pcm[0].toInt() in -10..0)
    }

    @Test fun noProtocolOnBlockedRouteAndNoSoundBeforeStart() = runBlocking {
        withTimeout(3_000) {
            val denied = EarTipFitPlayer.coordinate({ error("must stay closed") }) { Outcome.BLOCKED }
            assertEquals(Outcome.BLOCKED, denied)
            val gate = CompletableDeferred<Unit>()
            val outcome = EarTipFitPlayer.coordinate({ start ->
                gate.await()
                start()
            }) {
                assertFalse(it.start.isCompleted)
                it.ready.complete(Unit)
                assertFalse(it.start.isCompleted)
                gate.complete(Unit)
                it.start.await()
                it.finish.await()
                Outcome.COMPLETE
            }
            assertEquals(Outcome.COMPLETE, outcome)
        }
    }

    @Test fun losingTheRouteCancelsTheProtocol() = runBlocking {
        withTimeout(3_000) {
            var cleaned = false
            val result = EarTipFitPlayer.coordinate({ start ->
                try {
                    start()
                    awaitCancellation()
                } finally {
                    cleaned = true
                }
            }) {
                it.ready.complete(Unit)
                it.start.await()
                Outcome.INTERRUPTED
            }
            assertTrue(cleaned)
            assertEquals(Outcome.INTERRUPTED, result)
        }
    }

    @Test fun leavingTheScreenCancelsAudioBeforeAndAfterStart() = runBlocking {
        for (afterStart in listOf(false, true)) withTimeout(3_000) {
            val active = CompletableDeferred<Unit>()
            val released = CompletableDeferred<Unit>()
            val job = launch {
                EarTipFitPlayer.coordinate({ start ->
                    if (afterStart) start()
                    active.complete(Unit)
                    awaitCancellation()
                }) {
                    try {
                        it.ready.complete(Unit)
                        awaitCancellation()
                    } finally {
                        released.complete(Unit)
                    }
                }
            }
            active.await()
            job.cancelAndJoin()
            assertTrue(released.isCompleted)
        }
    }

    @Test fun optionalLocalFileDecodesExactlySixSecondsWithoutPlayback() {
        val path = System.getProperty("librepods.fit.wav") ?: return
        val bytes = File(path).readBytes()
        val clip = requireNotNull(EarTipFitPlayer.validatedClip(bytes))
        assertEquals(44_100 * 2 * 6, clip.size)
        assertTrue(clip.all { it.toInt() in -4096..4095 } && clip.any { it.toInt() != 0 })
        bytes[44] = (bytes[44].toInt() xor 1).toByte()
        assertNull(EarTipFitPlayer.validatedClip(bytes))
    }
}
