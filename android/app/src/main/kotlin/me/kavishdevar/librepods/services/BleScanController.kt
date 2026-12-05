package me.kavishdevar.librepods.services

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import me.kavishdevar.librepods.bluetooth.hasNearbyDevicesPermissions
import me.kavishdevar.librepods.bluetooth.nearbyScanSettings

private const val TAG = "LibrePodsService"
private const val NEARBY_SCAN_TAG = "NearbyScan"
private const val FAST_DISCOVERY_MS = 10_000L

/**
 * Monitors Apple advertisements with one scan. The default balanced mode gets a brief discovery
 * window on wake or disconnect. A local AirPods audio connection only needs low-power monitoring.
 */
@SuppressLint("MissingPermission")
internal class BleScanController(
    private val context: Context,
    private val handler: Handler,
    private val destroying: () -> Boolean,
    /** Microphone capture currently blocks BLE work. */
    private val captureBlocked: () -> Boolean,
    private val preferredMode: () -> Int,
    /** Nearby-devices permission was revoked; the service stops itself. */
    private val onPermissionLost: () -> Unit,
    private val onResult: (ScanResult) -> Unit,
) {
    private var scanGeneration = 0L
    /** Whether the service wants a scan; it survives temporary blocks and failures. */
    var requested = false
        private set
    /** Set once the saved devices are loaded; nothing is registered before that. */
    var ready = false
    private var activeScanner: BluetoothLeScanner? = null
    private var activeCallback: ScanCallback? = null
    private var activeMode: Int? = null
    private val scanStarts = ArrayDeque<Long>()
    private var retry: Runnable? = null
    private var audioConnected = false
    private var fastUntil = 0L
    private var screenOffAt = -FAST_DISCOVERY_MS
    private val endFastDiscovery = Runnable { if (requested) start() }

    private fun beginFastDiscovery() {
        val now = SystemClock.elapsedRealtime()
        if (!audioConnected && now >= fastUntil && context.getSystemService(PowerManager::class.java).isInteractive) {
            fastUntil = now + FAST_DISCOVERY_MS
        }
    }

    fun onScreenChanged(on: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (!on) {
            screenOffAt = now
            fastUntil = 0
        }
        if (!requested || audioConnected) return
        if (on && now - screenOffAt >= FAST_DISCOVERY_MS) beginFastDiscovery()
        start()
    }

    fun onAudioConnectionChanged(connected: Boolean) {
        if (connected == audioConnected) return
        audioConnected = connected
        if (connected) fastUntil = 0 else beginFastDiscovery()
        if (requested) start()
    }

    private fun scheduleRetry(delayMs: Long) {
        retry?.let(handler::removeCallbacks)
        retry = Runnable {
            retry = null
            if (requested && !destroying()) start()
        }.also { handler.postDelayed(it, delayMs) }
    }

    fun start() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post { start() }
            return
        }
        if (destroying()) return
        if (!requested) beginFastDiscovery()
        requested = true
        if (captureBlocked() || !ready) return
        if (!hasNearbyDevicesPermissions(context)) { stopActive(); onPermissionLost(); return }
        val now = SystemClock.elapsedRealtime()
        while (scanStarts.firstOrNull()?.let { now - it >= 30_000 } == true) scanStarts.removeFirst()
        val preferred = preferredMode()
        // Leave a registration available to lower the duty cycle, including on screen-off before sleep.
        val fast = !audioConnected && preferred == ScanSettings.SCAN_MODE_BALANCED && now < fastUntil &&
            (activeMode == ScanSettings.SCAN_MODE_LOW_LATENCY || scanStarts.size < 4)
        val mode = when {
            audioConnected -> ScanSettings.SCAN_MODE_LOW_POWER
            fast -> ScanSettings.SCAN_MODE_LOW_LATENCY
            else -> preferred
        }
        if (activeCallback != null && activeMode == mode) {
            retry?.let(handler::removeCallbacks)
            retry = null
            handler.removeCallbacks(endFastDiscovery)
            if (fast) handler.postDelayed(endFastDiscovery, fastUntil - now)
            return
        }
        if (scanStarts.size >= 5) {
            // Keep a healthy scan running until Android's rolling registration allowance recovers.
            scheduleRetry(30_000 - (now - scanStarts.first()) + 1)
            return
        }
        val scanner = try {
            val adapter = context.getSystemService(BluetoothManager::class.java).adapter ?: return
            if (!adapter.isEnabled) return
            adapter.bluetoothLeScanner ?: return
        } catch (_: SecurityException) { stopActive(); onPermissionLost(); return }
        stopActive()
        val generation = ++scanGeneration
        val filter = ScanFilter.Builder().setManufacturerData(0x004c, byteArrayOf()).build()
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                handler.post {
                    if (!destroying() && generation == scanGeneration) try { onResult(result) }
                    catch (_: SecurityException) { stopActive(); onPermissionLost() }
                }
            }
            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                results.sortedBy { it.timestampNanos }.forEach { onScanResult(ScanSettings.CALLBACK_TYPE_ALL_MATCHES, it) }
            }
            override fun onScanFailed(errorCode: Int) {
                handler.post {
                    if (generation != scanGeneration || destroying()) return@post
                    stopActive()
                    Log.w(TAG, "BLE scan failed: $errorCode")
                    if (errorCode != ScanCallback.SCAN_FAILED_FEATURE_UNSUPPORTED) scheduleRetry(30_000)
                }
            }
        }
        activeScanner = scanner
        activeCallback = callback
        activeMode = mode
        scanStarts.addLast(now)
        try {
            scanner.startScan(listOf(filter), nearbyScanSettings(mode), callback)
            if (fast) handler.postDelayed(endFastDiscovery, fastUntil - now)
            if (Log.isLoggable(NEARBY_SCAN_TAG, Log.DEBUG)) Log.d(NEARBY_SCAN_TAG, "BLE lid monitoring started: mode=$mode, reportDelay=0")
        } catch (_: SecurityException) {
            stopActive()
            onPermissionLost()
            Log.w(TAG, "Nearby devices permission is unavailable")
        } catch (_: Exception) {
            stopActive()
            scheduleRetry(30_000)
        }
    }

    fun stopActive() {
        retry?.let(handler::removeCallbacks)
        retry = null
        handler.removeCallbacks(endFastDiscovery)
        scanGeneration++
        val scanner = activeScanner
        val callback = activeCallback
        activeScanner = null
        activeCallback = null
        activeMode = null
        if (scanner != null && callback != null) runCatching { scanner.stopScan(callback) }
    }

    /** Withdraws the request and the active scan. Main thread only. */
    fun stop() {
        requested = false
        stopActive()
    }
}
