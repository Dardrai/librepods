/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.utils

import me.kavishdevar.librepods.core.devices.AppleSettings
import me.kavishdevar.librepods.database.Converters
import org.junit.Assert.*
import org.junit.Test

class NativeGameModePreferencesTest {
    @Test fun absentLegacyPreferenceKeepsGameModeOff() {
        val settings = Converters.bytesToAppleSettings(byteArrayOf(0xa0.toByte()))
        assertFalse(settings.nativeGameModeEnabled)
        assertNull(settings.nativeGameReceiverTargetMs)
    }

    @Test fun gameModeRoundTripPreservesOtherLocalChoices() {
        val settings = AppleSettings(hostAutoPause = false, earDetectionEnabled = false,
            nativeGameModeEnabled = true, nativeGameReceiverTargetMs = 25, callTakeoverEnabled = false)
        assertEquals(settings, Converters.bytesToAppleSettings(Converters.appleSettingsToBytes(settings)))
    }
}
