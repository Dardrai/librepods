/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

class StemProbeTest {
    private class Peer(scope: CoroutineScope) {
        private val monitor = Any()
        var at = 0L
        var allowed = true
        var idle = true
        var primary = 0L
        var pair: StemBinding? = StemBinding(1, 9, 2, 1)
        var commands = 0
        var ticks = 0
        val writes = mutableListOf<Int>()
        val regs = mutableMapOf(0x82 to 0, 0xd1 to 5, 0xd2 to 0, 0xfa to 2)
        var atWrite: (Int) -> Unit = {}
        var atReply: (Int) -> Unit = {}
        var atSample: () -> Unit = {}
        var inputs = byteArrayOf()
        val probe = StemProbe(scope, monitor, { pair }, { allowed }, ::send, { idle }, { at }, { primary }) {
            at += it
            if (it == 250L) { ticks++; atSample() }
            yield()
        }
        val state get() = probe.state.value

        private fun send(body: ByteArray, permit: () -> Boolean): Boolean {
            commands++
            atWrite(commands)
            if (!permit()) return false
            val set = body[0].toInt() == 0x42
            val service = body[3]
            val id = body[if (set) 8 else 7].toInt() and 255
            if (set) {
                writes.add(id)
                regs[id] = body[9].toInt() and 255
            }
            val value = byteArrayOf(id.toByte(), regs.getValue(id).toByte()) + ByteArray(if (id == 0xd2) 7 else 0)
            val payload = byteArrayOf(8, service) + if (set) byteArrayOf() else byteArrayOf(26, value.size.toByte()) + value
            atReply(commands)
            val reply = byteArrayOf(if (set) 74 else 90, payload.size.toByte()) + payload
            val answer = byteArrayOf(8, 0xcd.toByte(), 9, 16, 3) + inputs + reply
            probe.receive(byteArrayOf(0, 0, 16, 0, answer.size.toByte(), (answer.size ushr 8).toByte()) + answer)
            return true
        }

        suspend fun run(expectedPrimary: Long = primary, expectedProvider: Long = pair?.generation ?: -1L) {
            probe.start(expectedPrimary, expectedProvider)
            for (step in 0..200) {
                yield()
                if (state !in listOf(StemTestState.CHECKING, StemTestState.ENABLED, StemTestState.RESTORING)) return
            }
            fail("Attempt failed to finish")
        }

        fun restored() = assertEquals(mapOf(0x82 to 0, 0xd1 to 5, 0xd2 to 0, 0xfa to 2), regs)
    }

    @Test fun ownedSessionVerifiesTheRestorationAndCannotStartAgain() = runBlocking {
        val peer = Peer(this)
        peer.run()
        assertEquals(StemTestState.COMPLETE, peer.state)
        assertEquals(60, peer.ticks)
        assertEquals(listOf(0xd1, 0xd2, 0xfa, 0x82, 0xfa, 0xd2, 0xd1, 0xfa, 0x82), peer.writes)
        peer.restored()
        val previous = peer.commands
        peer.run()
        assertEquals(previous, peer.commands)
    }

    @Test fun driverVerificationAndCleanupAcceptInputInTheSameFrame() = runBlocking {
        fun input(service: Int, report: Int, size: Int) =
            byteArrayOf(58, (size + 4).toByte(), 8, service.toByte(), 26, size.toByte(), report.toByte()) +
                ByteArray(size - 1)
        val samples = input(8, 2, 28) + input(9, 0xd2, 28) + input(8, 5, 35) + input(9, 0xd5, 35)
        val peer = Peer(this)
        peer.atReply = { step ->
            peer.inputs = when (step) {
                12 -> samples // Driver GET follows four inputs in the observed 169-byte frame.
                13 -> samples + samples // A queued batch also shares the first cleanup SET acknowledgement.
                23 -> samples // Final GET must verify the restored driver value.
                else -> byteArrayOf()
            }
        }
        peer.atSample = {
            assertEquals(StemTestState.ENABLED, peer.state)
            assertEquals(1, peer.regs[0x82])
        }
        peer.run()
        assertEquals(StemTestState.COMPLETE, peer.state)
        assertEquals(60, peer.ticks)
        assertEquals(23, peer.commands)
        assertEquals(0x82, peer.writes.last())
        peer.restored()
    }

    @Test fun staleTapCannotEnableTheReplacementProviderOrAPrimaryThatVisitedTheCase() = runBlocking {
        val peer = Peer(this)
        peer.pair = peer.pair?.copy(generation = 2L)
        peer.run(expectedProvider = 1L)
        assertEquals(StemTestState.BUSY, peer.state)
        peer.primary = 2L
        peer.run(expectedPrimary = 0L)
        assertEquals(StemTestState.BUSY, peer.state)
        assertEquals(0, peer.commands)
        peer.run()
        assertEquals(StemTestState.COMPLETE, peer.state)
        peer.restored()
    }

    @Test fun busyOrMissingProviderNeverSendsAnyRequest() = runBlocking {
        val peer = Peer(this)
        peer.idle = false
        peer.run()
        assertEquals(StemTestState.BUSY, peer.state)
        peer.idle = true
        peer.pair = null
        peer.run()
        assertEquals(0, peer.commands)
    }

    @Test fun cancellationWhileWaitingForSocketPreventsAnActivatingWrite() = runBlocking {
        val peer = Peer(this)
        peer.atWrite = { if (it == 4) peer.probe.stop() }
        peer.run()
        assertEquals(StemTestState.STOPPED, peer.state)
        assertTrue(peer.writes.isEmpty())
        peer.restored()
    }

    @Test fun deadlineIsCheckedAfterWaitingForTheSocketAndOnReceive() = runBlocking {
        val blocked = Peer(this)
        blocked.atWrite = { if (it == 4) blocked.at += 1_200 }
        blocked.run()
        assertTrue(blocked.writes.isEmpty())
        val late = Peer(this)
        late.atReply = { if (it == 5) late.at += 1_200 }
        late.run()
        assertEquals(StemTestState.UNCONFIRMED, late.state)
        assertEquals(listOf(0xd1, 0xd1), late.writes)
        late.restored()
    }

    @Test fun callOrLeavingTheScreenRestoresOnlyTheOriginalPeer() = runBlocking {
        val peer = Peer(this)
        peer.atSample = { peer.allowed = false }
        peer.run()
        assertEquals(StemTestState.STOPPED, peer.state)
        assertEquals(1, peer.ticks)
        peer.restored()
        val other = Peer(this)
        other.atSample = {
            assertSame(other.pair, other.probe.gestureOwner)
            other.probe.stop()
            assertNull(other.probe.gestureOwner)
        }
        other.run()
        assertEquals(StemTestState.STOPPED, other.state)
        other.restored()
    }

    @Test fun reusedServiceIdsDoNotPermitRestoreOnReplacement() = runBlocking {
        val peer = Peer(this)
        peer.atSample = { peer.pair = peer.pair?.copy(generation = 2L) }
        peer.run()
        assertEquals(StemTestState.UNCONFIRMED, peer.state)
        assertEquals(12, peer.commands)
    }
}
