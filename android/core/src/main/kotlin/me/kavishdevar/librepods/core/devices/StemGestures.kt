package me.kavishdevar.librepods.core.devices

import me.kavishdevar.librepods.core.data.StemAction
import me.kavishdevar.librepods.core.data.StemCameraAction
import me.kavishdevar.librepods.core.data.StemPressBud
import me.kavishdevar.librepods.core.data.StemPressType
import me.kavishdevar.librepods.core.data.StemSwipeAction

/** Classified swipe forwarding has been captured on Pro 3; other families remain unverified. */
fun supportsStemSwipeScrolling(metadata: AppleMetadata): Boolean = metadata.model == AirPodsModel.AIRPODS_PRO_3

/** Host policy only: a completed write is not accessory readback or an acknowledgement. */
data class StemGestureControlState(
    val desiredMask: Int = 0,
    val requestedMask: Int? = null,
    val eligible: Boolean = false,
    val cameraActive: Boolean = false,
    val desiredButtonSend: Boolean = false,
    val requestedButtonSend: Boolean? = null,
    val scrollingActive: Boolean = false,
    val session: Long = 0,
    val ownerGeneration: Long = 0,
)

internal data class StemGestureContext(
    val localControlConnection: Boolean = false,
    val callActive: Boolean = false,
    val foregroundCameraPackage: String? = null,
    val foregroundAppPackage: String? = null,
    val scrollingAvailable: Boolean = false,
    val ownerGeneration: Long = 0,
    val primarySwitching: Boolean = false,
) {
    val eligible: Boolean get() = localControlConnection && !callActive && !primarySwitching
}

internal data class StemGesturePlan(
    val mask: Int = 0,
    val actions: Map<Pair<StemPressType, StemPressBud>, StemAction> = emptyMap(),
    val cameraActive: Boolean = false,
    val buttonSend: Boolean = false,
) {
    fun action(type: StemPressType, bud: StemPressBud): StemAction? = actions[type to bud]
}

internal val clickPressTypes = listOf(
    StemPressType.SINGLE_PRESS, StemPressType.DOUBLE_PRESS, StemPressType.TRIPLE_PRESS,
)

internal fun AppleSettings.clickAction(type: StemPressType, bud: StemPressBud): StemAction {
    val left = bud == StemPressBud.LEFT
    val saved = when (type) {
        StemPressType.SINGLE_PRESS -> if (left) leftSinglePressAction else rightSinglePressAction
        StemPressType.DOUBLE_PRESS -> if (left) leftDoublePressAction else rightDoublePressAction
        StemPressType.TRIPLE_PRESS -> if (left) leftTriplePressAction else rightTriplePressAction
        else -> StemAction.NATIVE
    }
    return saved.takeIf { it in StemAction.clickActions } ?: StemAction.NATIVE
}

internal fun AppleSettings.withStemAction(type: StemPressType, bud: StemPressBud, action: StemAction): AppleSettings {
    val left = bud == StemPressBud.LEFT
    return when (type) {
        StemPressType.SINGLE_PRESS -> if (left) copy(leftSinglePressAction = action) else copy(rightSinglePressAction = action)
        StemPressType.DOUBLE_PRESS -> if (left) copy(leftDoublePressAction = action) else copy(rightDoublePressAction = action)
        StemPressType.TRIPLE_PRESS -> if (left) copy(leftTriplePressAction = action) else copy(rightTriplePressAction = action)
        StemPressType.LONG_PRESS -> if (left) copy(leftLongPressAction = action) else copy(rightLongPressAction = action)
        else -> this
    }
}

internal fun validStemAction(type: StemPressType, action: StemAction): Boolean = when (type) {
    in clickPressTypes -> action in StemAction.clickActions
    StemPressType.LONG_PRESS -> action == StemAction.DIGITAL_ASSISTANT || action == StemAction.CYCLE_NOISE_CONTROL_MODES
    else -> false
}

private fun AppleSettings.holdAction(bud: StemPressBud): StemAction {
    val saved = if (bud == StemPressBud.LEFT) leftLongPressAction else rightLongPressAction
    return if (saved == StemAction.DIGITAL_ASSISTANT) saved else StemAction.CYCLE_NOISE_CONTROL_MODES
}

private fun StemPressType.delegationMask(): Int = when (this) {
    // On 9B47 a delegated single also swallows undelegated double/triple presses.
    StemPressType.SINGLE_PRESS -> 0x07
    StemPressType.DOUBLE_PRESS -> 0x02
    StemPressType.TRIPLE_PRESS -> 0x04
    StemPressType.LONG_PRESS -> 0x08
    else -> 0
}

private fun StemPressType.wireBit(): Int = when (this) {
    StemPressType.SINGLE_PRESS -> 0x01
    StemPressType.DOUBLE_PRESS -> 0x02
    StemPressType.TRIPLE_PRESS -> 0x04
    StemPressType.LONG_PRESS -> 0x08
    else -> 0
}

private fun AppleSettings.cameraTrigger(context: StemGestureContext): StemPressType? {
    if (cameraPackage.isNullOrBlank() || cameraPackage != context.foregroundCameraPackage) return null
    if (context.foregroundAppPackage != null && cameraPackage != context.foregroundAppPackage) return null
    return when (cameraAction) {
        StemCameraAction.OFF -> null
        StemCameraAction.SINGLE -> StemPressType.SINGLE_PRESS
        StemCameraAction.HOLD -> StemPressType.LONG_PRESS
    }
}

/** AACP 0x39 owns each selected family from BOTH buds; native choices need host fallbacks. */
internal fun AppleSettings.stemGesturePlan(context: StemGestureContext): StemGesturePlan {
    if (!context.eligible) return StemGesturePlan()
    val camera = cameraTrigger(context)
    val scrolling = context.scrollingAvailable && context.foregroundAppPackage != null &&
        effectiveStemSwipeAction(context.foregroundAppPackage) == StemSwipeAction.SCROLL_SCREEN
    val mask = gestureMask(context.foregroundAppPackage, camera)
    val actions = delegatedActions(mask, scrolling, context.foregroundAppPackage, camera)
    // Button Send replaces the general dispatch as well as the separate swipe path.
    return StemGesturePlan(if (scrolling) 0 else mask, actions, camera != null, scrolling)
}

private fun AppleSettings.gestureMask(foregroundAppPackage: String?, camera: StemPressType?): Int {
    var mask = camera?.delegationMask() ?: 0
    for (type in clickPressTypes) {
        if (StemPressBud.entries.any { stemClickAction(type, it, foregroundAppPackage) != StemAction.NATIVE })
            mask = mask or type.delegationMask()
    }
    if (StemPressBud.entries.any { holdAction(it) == StemAction.DIGITAL_ASSISTANT }) mask = mask or 0x08
    return mask
}

private fun AppleSettings.delegatedActions(mask: Int, scrolling: Boolean, foregroundAppPackage: String?,
                                          camera: StemPressType?): Map<Pair<StemPressType, StemPressBud>, StemAction> =
    buildMap {
        for (type in clickPressTypes + StemPressType.LONG_PRESS) {
            if (!scrolling && mask and type.wireBit() == 0) continue
            for (bud in StemPressBud.entries) {
                put(type to bud, delegatedAction(type, bud, foregroundAppPackage, camera))
            }
        }
        if (scrolling) for (bud in StemPressBud.entries) {
            put(StemPressType.SWIPE_UP to bud, StemAction.SCROLL_UP)
            put(StemPressType.SWIPE_DOWN to bud, StemAction.SCROLL_DOWN)
        }
    }

private fun AppleSettings.delegatedAction(type: StemPressType, bud: StemPressBud,
                                         foregroundAppPackage: String?, camera: StemPressType?): StemAction {
    if (type == camera) return StemAction.CAMERA_SHUTTER
    val choice = if (type == StemPressType.LONG_PRESS) holdAction(bud) else stemClickAction(type, bud, foregroundAppPackage)
    return if (choice == StemAction.NATIVE) StemAction.defaultActions.getValue(type) else choice
}
