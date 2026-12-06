package me.kavishdevar.librepods.core.bluetooth

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RootlessSupportTest {
    @Test fun recognizesTheBluetoothBuildsSupportedWithoutRoot() {
        assertTrue(isKnownRootlessBluetoothBuild(37, "unknown", ""))
        assertTrue(isKnownRootlessBluetoothBuild(36, "Google", "CP1A.123"))
        assertFalse(isKnownRootlessBluetoothBuild(36, "Google", "BP2A.123"))
        assertTrue(isKnownRootlessBluetoothBuild(36, "OnePlus", ""))
        assertFalse(isKnownRootlessBluetoothBuild(35, "OnePlus", ""))
    }
}
