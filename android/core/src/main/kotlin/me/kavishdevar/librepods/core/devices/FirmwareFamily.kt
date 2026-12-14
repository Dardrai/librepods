/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.devices

/**
 * Apple's catalog, the Bluetooth information report and the two UARP peers use
 * different identifiers. In particular A2618 is a catalog ID, not a peer.
 * The third retail model number can identify the pair but is not a third bud.
 */
enum class FirmwareFamily(
    val model: AirPodsModel,
    val catalogId: String,
    val budModels: Set<String>,
    val caseModel: String,
    val requiresCaseSigning: Boolean = false,
) {
    PRO_3(AirPodsModel.AIRPODS_PRO_3, "A3064", setOf("A3064", "A3063"), "A3122", true),
    PRO_2_LIGHTNING(AirPodsModel.AIRPODS_PRO_2_LIGHTNING, "A2618", setOf("A2699", "A2698"), "A2700", true),
    PRO_2_USBC(AirPodsModel.AIRPODS_PRO_2_USBC, "A3048", setOf("A3048", "A3047"), "A2968", true),
    AIRPODS_4(AirPodsModel.AIRPODS_4, "A3053", setOf("A3053", "A3050"), "A3058"),
    AIRPODS_4_ANC(AirPodsModel.AIRPODS_4_ANC, "A3056", setOf("A3056", "A3055"), "A3059"),
    AIRPODS_5(AirPodsModel.AIRPODS_5, "A3532", setOf("A3532", "A3531"), "A3530"),
    AIRPODS_5_WCC(AirPodsModel.AIRPODS_5_WCC, "A3440", setOf("A3440", "A3439"), "A3529");

    val components = budModels + caseModel

    companion object {
        fun fromCatalog(id: String) = entries.firstOrNull { it.catalogId == id }

        fun forDevice(info: AppleMetadata): FirmwareFamily? {
            if (AirPodsModel.fromModelNumber(info.modelNumber) != info.model) return null
            return entries.firstOrNull { it.model == info.model }
        }
    }
}
