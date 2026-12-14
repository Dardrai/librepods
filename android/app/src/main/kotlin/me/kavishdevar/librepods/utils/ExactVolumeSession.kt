/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.utils

import android.bluetooth.BluetoothDevice
import android.content.Context
import android.media.AudioManager
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import java.lang.ref.WeakReference
import java.util.Optional
import kotlin.math.roundToInt
import me.kavishdevar.librepods.BuildConfig

/** Bluetooth-process owner. The UI can disappear while a command is in flight.
 * Restoration runs here without depending on another app poll or a live binder. */
internal object ExactVolumeSession {
    private const val TAG = "LibrePodsVolume"
    @Volatile private var adapterRef = WeakReference<Context>(null)
    var adapter: Context?
        get() = adapterRef.get()
        set(value) { adapterRef = WeakReference(value) }
    private val worker by lazy {
        Handler(HandlerThread("LibrePodsVolumeCheck").apply { start() }.looper)
    }
    private var current: Check? = null

    private class Check(val owner: Long, val peer: ByteArray, val device: Route,
                        val trip: ExactVolumeRoundTrip) {
        var cancel = false
    }

    private fun blocked(reason: String): LongArray {
        Log.i(TAG, "Blocked $reason")
        return longArrayOf(6, -1, -1, -1, -1)
    }

    private fun proof(peer: ByteArray) = VolumeProof.parse(NativeBridge.volumeProof(peer))

    @Synchronized fun request(owner: Long, peer: ByteArray, action: Int, target: Int?): LongArray {
        if (!BuildConfig.HEARING_BENCH || owner <= 0 || peer.size != 6 || action !in 0..2)
            return blocked("invalid request")
        val existing = current
        if (action != 1) {
            if (existing == null || existing.owner != owner || !existing.peer.contentEquals(peer))
                return blocked("no owned check")
            if (action == 0) existing.cancel = true
            return existing.trip.result()
        }
        if (existing?.trip?.active == true) return blocked("busy")
        val host = adapter ?: return blocked("adapter unavailable")
        val start = proof(peer) ?: return blocked("no control link")
        val trip = ExactVolumeRoundTrip.begin(start, target ?: (start.level - 1), SystemClock.elapsedRealtime())
            ?: return blocked("original or target unavailable")
        val route = runCatching { Route(host, peer) }.getOrElse { return blocked(it.javaClass.simpleName) }
        if (!route.matches() || !route.idleAt(start.level)) return blocked("inactive or busy output")
        if (proof(peer) != start) return blocked("level changed")
        val check = Check(owner, peer.copyOf(), route, trip)
        current = check
        if (!worker.postDelayed({ tick(check) }, 35)) {
            current = null
            return blocked("timer unavailable")
        }
        Log.i(TAG, "Start original=" + start.level + " temporary=" + trip.target)
        // The observer must witness an actual transmission and receiver reply.
        // Even a dispatch error leaves the watchdog armed.
        runCatching { route.send(trip.target) }.onFailure { check.cancel = true }
        return trip.result()
    }

    @Synchronized fun retire(owner: Long) {
        current?.takeIf { it.owner == owner }?.let {
            it.cancel = true
            if (!it.trip.active) current = null
        }
    }

    @Synchronized private fun tick(check: Check) {
        if (current !== check || !check.trip.active) return
        val trip = check.trip
        val prior = trip.phase
        val p = runCatching { proof(check.peer) }.getOrNull()
        if (p == null || !check.device.matches()) {
            trip.abandon()
        } else {
            val restore = trip.observe(p, SystemClock.elapsedRealtime(), check.cancel)
            if (restore != null) {
                if (proof(check.peer) == p && check.device.matches()) {
                    runCatching { check.device.send(restore) }
                } else trip.abandon()
            }
        }
        if (trip.phase != prior) Log.i(TAG, "State=" + trip.phase + " tx=" + p?.request +
            " label=" + p?.label + " accepted=" + p?.accepted)
        if (trip.active) worker.postDelayed({ tick(check) }, 35)
        else if (check.cancel) current = null
    }

    // Only the Pixel profile with the verified native volume observer can
    // enter here. Use the existing service and BR/EDR address selection.
    private class Route(host: Context, peer: ByteArray) {
        private val owner = WeakReference(host)
        private fun Any.get(name: String): Any =
            javaClass.getDeclaredMethod(name).apply { isAccessible = true }.invoke(this)
                ?: error("No active service")
        private fun Any.field(name: String) =
            javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)
                ?: error("No active interface")
        private fun profile() =
            (checkNotNull(owner.get()).get("getProfileManager").get("getAvrcpTarget") as Optional<*>).get()
        private val service = checkNotNull(profile())
        private val device = service.get("getA2dpActiveDevice") as BluetoothDevice
        private val native = service.field("mNativeInterface")
        private val manager = service.field("mVolumeManager")
        private val supported = manager.javaClass.getDeclaredMethod("getAbsoluteVolumeSupported",
            BluetoothDevice::class.java).apply { isAccessible = true }
        private val write = native.javaClass.getDeclaredMethod("sendVolumeChanged",
            BluetoothDevice::class.java, Int::class.javaPrimitiveType).apply { isAccessible = true }
        private val audio = checkNotNull(host.getSystemService(AudioManager::class.java))
        private val stream = AudioManager.STREAM_MUSIC
        private val index = audio.getStreamVolume(stream)
        private val maximum = audio.getStreamMaxVolume(stream)
        init {
            require(device.address.split(':').map { it.toInt(16).toByte() }.toByteArray().contentEquals(peer))
        }

        fun idleAt(level: Int) = !audio.isMusicActive && audio.mode == AudioManager.MODE_NORMAL &&
            maximum > 0 && index == (level * maximum / 127.0).roundToInt()

        fun matches() = runCatching {
            val host = owner.get() ?: return@runCatching false
            adapter === host && profile() === service && service.get("getA2dpActiveDevice") == device &&
                service.field("mNativeInterface") === native && supported.invoke(manager, device) == true &&
                index > 0 && audio.getStreamVolume(stream) == index && !audio.isStreamMute(stream) &&
                !audio.isVolumeFixed && audio.getStreamMaxVolume(stream) == maximum
        }.getOrDefault(false)

        fun send(level: Int) {
            require(level in 1..127)
            write.invoke(native, device, level)
        }
    }
}
