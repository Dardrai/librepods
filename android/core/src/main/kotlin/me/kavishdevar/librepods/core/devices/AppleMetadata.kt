package me.kavishdevar.librepods.core.devices

import kotlinx.serialization.Serializable

@Serializable
data class AppleMetadata(
    override val name: String = "",

    val model: AirPodsModel = AirPodsModel.UNKNOWN,
    val modelName: String = "",
    val modelNumber: String = "",
    val manufacturer: String = "",

    val serialNumber: String = "",
    val leftSerialNumber: String = "",
    val rightSerialNumber: String = "",

    val version1: String = "",
    val version2: String = "",
    val version3: String = "",

    val hardwareRevision: String = "",
    val updaterIdentifier: String = "",
): DeviceMetadata {
    val publicFirmware: String? get() = AirPodsFirmware.publicVersion(version1, version3)
    val firmwareMajor: Int? get() = publicFirmware?.let(AirPodsFirmware::major)
    val supportsDirectedMotionFirmware: Boolean
        get() = model == AirPodsModel.AIRPODS_PRO_3 && publicFirmware?.let {
            (FirmwareCatalog.compareBuilds("A3064", it, "9B47") ?: -1) >= 0
        } == true
    override val iconName: String
        get() = AirPodsSpecs.getSpec(model).genericIconName
}
