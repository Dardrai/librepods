/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth

import android.os.Build

fun isKnownRootlessBluetoothBuild(
    sdk: Int = Build.VERSION.SDK_INT,
    manufacturer: String = Build.MANUFACTURER,
    buildId: String = Build.ID,
): Boolean {
    if (sdk >= 37) return true
    if (sdk != 36) return false
    return when (manufacturer.lowercase()) {
        "google" -> buildId.startsWith("CP1A")
        "oneplus", "oppo", "realme" -> true
        else -> false
    }
}
