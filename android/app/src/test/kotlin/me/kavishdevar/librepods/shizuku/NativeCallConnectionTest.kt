package me.kavishdevar.librepods.shizuku

import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothProfile
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NativeCallConnectionTest {
    private val pair = "AA:BB:CC:DD:EE:FF"

    @Test fun anIdleOrSelectedHeadsetAllowsCallRouting() {
        assertTrue(NativeCallConnection.permitsRoute(pair, null, BluetoothProfile.STATE_DISCONNECTED,
            BluetoothHeadset.STATE_AUDIO_DISCONNECTED))
        assertTrue(NativeCallConnection.permitsRoute(pair, pair, BluetoothProfile.STATE_CONNECTED,
            BluetoothHeadset.STATE_AUDIO_CONNECTED))
    }

    @Test fun anotherActiveHeadsetOrUnknownStatesBlockCallRouting() {
        assertFalse(NativeCallConnection.permitsRoute(pair, "00:11:22:33:44:55", BluetoothProfile.STATE_CONNECTED,
            BluetoothHeadset.STATE_AUDIO_CONNECTED))
        assertFalse(NativeCallConnection.permitsRoute(pair, pair, -1, BluetoothHeadset.STATE_AUDIO_DISCONNECTED))
        assertFalse(NativeCallConnection.permitsRoute(pair, pair, BluetoothProfile.STATE_CONNECTED, -1))
    }

    @Test fun aConnectingAudioChannelNeedsEvidenceOfTheSelectedHeadset() {
        assertFalse(NativeCallConnection.permitsRoute(pair, null, BluetoothProfile.STATE_CONNECTING,
            BluetoothHeadset.STATE_AUDIO_CONNECTING))
        assertTrue(NativeCallConnection.permitsRoute(pair, null, BluetoothProfile.STATE_CONNECTED,
            BluetoothHeadset.STATE_AUDIO_CONNECTING))
        assertTrue(NativeCallConnection.permitsRoute(pair, pair, BluetoothProfile.STATE_CONNECTING,
            BluetoothHeadset.STATE_AUDIO_CONNECTING))
    }
}
