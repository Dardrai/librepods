package me.kavishdevar.librepods.shizuku

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothProfile
import android.content.AttributionSource
import android.content.Context
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.IInterface
import android.os.Process
import java.lang.reflect.Method
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Inspect the selected HFP route without connecting or changing the active headset. */
internal class NativeCallConnection(private val context: Context, address: String,
    private val owner: IPlaybackRecoveryOwner) : IBinder.DeathRecipient {
    private val address = A2dpRecoveryGuard(address).address
    @Volatile private var cancelled = false
    override fun binderDied() { cancelled = true }
    private fun current() = !cancelled && runCatching { owner.isCurrent }.getOrDefault(false)

    @SuppressLint("MissingPermission")
    fun allowsCallRouting(): Boolean {
        for (permission in listOf("BLUETOOTH_CONNECT", "BLUETOOTH_PRIVILEGED", "READ_PHONE_STATE")) {
            check(context.checkPermission("android.permission.$permission", Process.myPid(), Process.myUid()) ==
                PackageManager.PERMISSION_GRANTED) { "Native call access is unavailable" }
        }
        val adapter = ShellBluetooth.adapter(context)
        if (!adapter.isEnabled || !current()) return false
        val device = adapter.bondedDevices.singleOrNull { it.address == address } ?: return false
        if (!A2dpRecoveryGuard.isAirPodsCandidate(device.bondState == BluetoothDevice.BOND_BONDED,
                device.type in setOf(BluetoothDevice.DEVICE_TYPE_CLASSIC, BluetoothDevice.DEVICE_TYPE_DUAL),
                device.uuids?.map { it.uuid.toString() }.orEmpty())) return false
        return checkHeadset(adapter, device)
    }

    @SuppressLint("MissingPermission")
    private fun checkHeadset(adapter: BluetoothAdapter, device: BluetoothDevice): Boolean {
        val ready = CountDownLatch(1)
        val gate = Any()
        var closed = false
        var headset: BluetoothHeadset? = null
        val listener = object : BluetoothProfile.ServiceListener {
            override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                val keep = synchronized(gate) {
                    if (closed || profile != BluetoothProfile.HEADSET || proxy !is BluetoothHeadset) false
                    else { headset = proxy; true }
                }
                if (keep) ready.countDown() else adapter.closeProfileProxy(profile, proxy)
            }
            override fun onServiceDisconnected(profile: Int) { cancelled = true; ready.countDown() }
        }
        owner.asBinder().linkToDeath(this, 0)
        try {
            if (!adapter.getProfileProxy(context, listener, BluetoothProfile.HEADSET) ||
                !ready.await(1500, TimeUnit.MILLISECONDS)) return false
            val proxy = synchronized(gate) { headset } ?: return false
            return inspectRoute(device, proxy) {
                adapter.isEnabled && device.bondState == BluetoothDevice.BOND_BONDED &&
                    synchronized(gate) { !closed && headset === proxy }
            }
        } finally {
            val captured = synchronized(gate) { closed = true; headset.also { headset = null } }
            captured?.let { adapter.closeProfileProxy(BluetoothProfile.HEADSET, it) }
            runCatching { owner.asBinder().unlinkToDeath(this, 0) }
        }
    }

    @SuppressLint("MissingPermission", "SoonBlockedPrivateApi")
    private fun inspectRoute(device: BluetoothDevice, proxy: BluetoothHeadset, stillSelected: () -> Boolean): Boolean {
        val serviceGetter = BluetoothHeadset::class.java.getDeclaredMethod("getService").apply { isAccessible = true }
        val service = serviceGetter.invoke(proxy) as? IInterface ?: return false
        val serviceType = Class.forName("android.bluetooth.IBluetoothHeadset")
        val source = context.attributionSource
        val policy = serviceType.getMethod("getConnectionPolicy", BluetoothDevice::class.java, AttributionSource::class.java)
        val audio = serviceType.getMethod("getAudioState", BluetoothDevice::class.java, AttributionSource::class.java)
        val active = serviceType.getMethod("getActiveDevice", AttributionSource::class.java)

        fun available() = current() && stillSelected() && policyAllows(device, proxy, service, serviceGetter, policy)
        fun activeAddress() = (active.invoke(service, source) as? BluetoothDevice)?.address
        if (proxy.connectedDevices.any { it.address != address } ||
            activeAddress()?.let { it != address } == true || !available()) return false
        val state = proxy.getConnectionState(device)
        val selected = activeAddress()
        val sco = audio.invoke(service, device, source) as Int
        return available() && permitsRoute(address, selected, state, sco)
    }

    private fun policyAllows(
        device: BluetoothDevice,
        proxy: BluetoothHeadset,
        service: IInterface,
        serviceGetter: Method,
        policy: Method,
    ): Boolean {
        val binder = service.asBinder()
        fun sameService() = serviceGetter.invoke(proxy) === service && binder.isBinderAlive
        if (!sameService() || !binder.pingBinder()) return false
        if (policy.invoke(service, device, context.attributionSource) !in setOf(0, 100)) return false
        return sameService() && current()
    }

    companion object {
        // A quiet headset may have no active HFP route. During a SCO transition
        // require evidence that the selected headset owns or has connected HFP.
        internal fun permitsRoute(address: String, active: String?, profile: Int, audio: Int): Boolean {
            if (active != null && active != address) return false
            if (profile !in BluetoothProfile.STATE_DISCONNECTED..BluetoothProfile.STATE_DISCONNECTING) return false
            return when (audio) {
                BluetoothHeadset.STATE_AUDIO_DISCONNECTED, BluetoothHeadset.STATE_AUDIO_CONNECTED -> true
                BluetoothHeadset.STATE_AUDIO_CONNECTING -> active == address || profile == BluetoothProfile.STATE_CONNECTED
                else -> false
            }
        }
    }
}
