/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.AudioSourcePacket
import me.kavishdevar.librepods.core.bluetooth.aacp.packet.InformationPacket
import me.kavishdevar.librepods.core.bluetooth.aacp.types.AudioSource
import me.kavishdevar.librepods.core.bluetooth.aacp.types.AudioSourceType
import me.kavishdevar.librepods.core.bluetooth.aacp.types.ControlCommandIdentifier
import me.kavishdevar.librepods.core.bluetooth.aacp.types.MessageOpcode
import me.kavishdevar.librepods.core.devices.AirPodsModel
import me.kavishdevar.librepods.core.devices.AppleMetadata
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** A single, explicit diagnostic refresh. Neither mode is saved as a connection preference. */
enum class StemDiscoveryMode { CONTROL, FAST_CONNECT, REOPEN }

internal fun AppleMetadata.supportsStemDiscovery() =
    model == AirPodsModel.AIRPODS_PRO_3 && publicFirmware == "9B47"

/** Only the first socket uses this reader. No settings or sensor state escapes to the live session. */
internal class StemDiscoveryTrial(
    val mode: StemDiscoveryMode,
    val media: AudioSource? = null,
    private val diagnostic: (String) -> Unit = {},
) {
    init { require(mode != StemDiscoveryMode.REOPEN) }

    private val used = AtomicBoolean()
    private val accepted = CountDownLatch(1)
    private val stopped = CountDownLatch(1)
    private val finished = CountDownLatch(1)
    @Volatile private var discovered = false

    @Synchronized fun finish(requested: Boolean) {
        if (finished.count == 0L) return
        discovered = requested
        finished.countDown()
    }

    /** The service watchdog can interrupt either socket even if connect or a write blocks. */
    fun awaitRequest(): Boolean = finished.await(11, TimeUnit.SECONDS) && discovered

    fun first(input: InputStream, output: OutputStream, current: () -> Boolean): Boolean {
        if (!used.compareAndSet(false, true)) return false
        if (!current()) return reject("control session changed before handshake")
        val started = System.nanoTime()
        output.write(settingsConnectPacket().rawPacket)
        output.flush()
        // The owner always closes the private socket, unblocking read even on timeout.
        val reader = readUntilClosed(input)
        try {
            if (!accepted.await(8, TimeUnit.SECONDS) || System.nanoTime() - started >= 8_000_000_000L)
                return reject("handshake timeout")
            // The first scheduled slot landed about 250 ms after acceptance in N013 and P013.
            if (stopped.await(250, TimeUnit.MILLISECONDS)) return false
            if (!current() || stopped.count == 0L) return reject("control session changed before slot")
            if (mode == StemDiscoveryMode.FAST_CONNECT) {
                output.write(byteArrayOf(4, 0, 4, 0, MessageOpcode.FAST_CONNECT_COMPLETE.value, 0))
                output.flush()
            }
            diagnostic("slot completed")
            return !stopped.await(1, TimeUnit.SECONDS) && current()
        } finally {
            reader.cancel()
        }
    }

    private fun readUntilClosed(input: InputStream) = CoroutineScope(Dispatchers.IO).launch {
        try {
            val buffer = ByteArray(65_535)
            while (true) {
                val n = input.read(buffer)
                if (n <= 0 && isActive) diagnostic("peer closed socket")
                if (n <= 0 || !observe(buffer.copyOf(n))) break
            }
        } catch (expected: IOException) {
            if (isActive) diagnostic("socket read failed")
        } finally {
            stopped.countDown()
            accepted.countDown()
        }
    }

    private fun reject(reason: String): Boolean {
        diagnostic(reason)
        return false
    }

    private fun observe(packet: ByteArray): Boolean {
        if (settingsDisconnectRequest(packet)) return reject("peer service close")
        if (packet.size >= 4 && packet[0] == 1.toByte() && packet[2] == 4.toByte()) {
            if (!successfulSettingsConnectResponse(packet)) return reject("handshake rejected length=${packet.size}")
            diagnostic("handshake accepted")
            accepted.countDown()
        }
        // A malformed source report must not disappear behind the generic message guard.
        if (packet.getOrNull(4) == MessageOpcode.AUDIO_SOURCE.value && packet[0] == 4.toByte() && packet[2] == 4.toByte())
            return allowedSource(packet)
        if (!validAacpMessage(packet)) return true
        // Do not prime through an intervening bud change, audio takeover or call.
        return when (MessageOpcode.fromByte(packet[4])) {
            MessageOpcode.BUD_SWAP_PROCEDURE, MessageOpcode.SWAP_IMMINENT_CONFIRM,
            MessageOpcode.BUD_SWAP_COMPLETE, MessageOpcode.SWAP_COMPLETE_CONFIRM -> reject("bud swap")
            MessageOpcode.CONTROL_COMMAND -> allowedControl(packet)
            MessageOpcode.INFORMATION -> supportedInfo(packet)
            else -> true
        }
    }

    private fun allowedSource(packet: ByteArray): Boolean {
        val source = try {
            AudioSourcePacket.parse(packet).audioSource
        } catch (ignored: IllegalArgumentException) {
            return reject("invalid source report length=${packet.size}")
        }
        return if (media == null) {
            source.type == AudioSourceType.NONE || reject("busy source type=${source.type.value.toInt() and 255}")
        } else {
            (source.type == AudioSourceType.MEDIA && source == media) || reject("media source changed")
        }
    }

    private fun allowedControl(packet: ByteArray): Boolean {
        if (packet.size != 11) return reject("invalid control length=${packet.size}")
        return packet[6] != ControlCommandIdentifier.OWNS_CONNECTION.value ||
            packet[7] == 1.toByte() || reject("ownership declined")
    }

    // Some successful captures have no early metadata. If present it must agree with the live pair.
    private fun supportedInfo(packet: ByteArray) = try {
        InformationPacket.parse(packet).metadata.supportsStemDiscovery() || reject("unsupported model or firmware")
    } catch (ignored: IllegalArgumentException) {
        reject("invalid device information")
    }
}
