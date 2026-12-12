/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.utils

import me.kavishdevar.librepods.BuildConfig
import me.kavishdevar.librepods.core.devices.AppleSettings
import me.kavishdevar.librepods.database.Converters
import org.junit.Assert.*
import org.junit.Test

class NativeGameModePreferencesTest {
    @Test fun freshAndLegacySettingsUseTheBuildTargetWithoutSavingAnOverride() {
        assertEquals(60, NativeGameModePolicy.DEFAULT_TARGET_MS)
        val legacy = Converters.bytesToAppleSettings(byteArrayOf(0xa0.toByte()))
        for (settings in listOf(AppleSettings(), legacy)) {
            assertFalse(settings.nativeGameModeEnabled)
            assertNull(settings.nativeGameReceiverTargetMs)
            assertEquals(BuildConfig.GAME_RECEIVER_TARGET_MS,
                NativeGameModePolicy.configuredTargetMs(settings.nativeGameReceiverTargetMs))
        }
    }

    @Test fun gameModeRoundTripPreservesOtherLocalChoices() {
        for (target in listOf(15, 25, 30, 60)) {
            val settings = AppleSettings(hostAutoPause = false, earDetectionEnabled = false,
                nativeGameModeEnabled = true, nativeGameReceiverTargetMs = target)
            val saved = Converters.bytesToAppleSettings(Converters.appleSettingsToBytes(settings))
            assertEquals(settings, saved)
            assertEquals(if (BuildConfig.GAME_RECEIVER_TARGET_LOCKED) BuildConfig.GAME_RECEIVER_TARGET_MS else target,
                NativeGameModePolicy.configuredTargetMs(saved.nativeGameReceiverTargetMs))
        }
    }
}
