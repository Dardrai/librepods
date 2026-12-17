/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.presentation.search

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.LocalContentColor
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.drawscope.ContentDrawScope
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.DrawModifierNode
import androidx.compose.ui.node.LayoutAwareModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.ObserverModifierNode
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.node.observeReads
import androidx.compose.ui.node.requireDensity
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.relocation.bringIntoView
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.kavishdevar.librepods.presentation.navigation.Screen

/** The setting a search result leads to: the row with this label on this screen. */
@Stable
internal class SettingsSearchTarget(val screen: Screen, val label: String) {
    /** Set by the first matching row once it is on screen, so that only one row answers. */
    var reached by mutableStateOf(false)
}

/** Carries the chosen result from the search page to the page it opens. */
@Stable
internal class SettingsSearchTargets {
    var current by mutableStateOf<SettingsSearchTarget?>(null)
}

internal val LocalSettingsSearchTargets = staticCompositionLocalOf<SettingsSearchTargets?> { null }

/** The target of the page being composed; null on every other page. */
internal val LocalSettingsSearchTarget = compositionLocalOf<SettingsSearchTarget?> { null }

/** How long a page gets to show the row before the search is forgotten. */
internal const val SETTINGS_SEARCH_TARGET_MILLIS = 6_000L

/** Lets a settings search scroll to this row and mark it for a moment. */
internal fun Modifier.settingsSearchTarget(label: String): Modifier = this then SettingsSearchTargetElement(label)

private data class SettingsSearchTargetElement(val label: String) : ModifierNodeElement<SettingsSearchTargetNode>() {
    override fun create() = SettingsSearchTargetNode(label)
    override fun update(node: SettingsSearchTargetNode) { node.label = label }
    override fun InspectorInfo.inspectableProperties() {
        name = "settingsSearchTarget"
        properties["label"] = label
    }
}

private class SettingsSearchTargetNode(var label: String) : Modifier.Node(), CompositionLocalConsumerModifierNode,
    ObserverModifierNode, LayoutAwareModifierNode, DrawModifierNode {
    private val mark = Animatable(0f)
    private var coordinates: LayoutCoordinates? = null

    override fun onAttach() = onObservedReadsChanged()

    override fun onDetach() { coordinates = null }

    // A lazy list composes rows ahead of time. Only a placed row can be scrolled to.
    override fun onPlaced(coordinates: LayoutCoordinates) {
        this.coordinates = coordinates
        reveal()
    }

    override fun onObservedReadsChanged() {
        observeReads { currentValueOf(LocalSettingsSearchTarget) }
        reveal()
    }

    private fun reveal() {
        val target = currentValueOf(LocalSettingsSearchTarget) ?: return
        if (target.reached || coordinates?.isAttached != true || !target.names(label)) return
        target.reached = true
        coroutineScope.launch {
            // The page header covers the top of the list, and the navigation bar its end.
            val margin = with(requireDensity()) { 120.dp.toPx() }
            bringIntoView {
                coordinates?.takeIf { it.isAttached }?.size?.let { size ->
                    Rect(0f, -margin, size.width.toFloat(), size.height + margin)
                }
            }
            mark.animateTo(1f, tween(MARK_IN_MILLIS))
            delay(MARK_HOLD_MILLIS)
            mark.animateTo(0f, tween(MARK_OUT_MILLIS))
        }
    }

    override fun ContentDrawScope.draw() {
        drawContent()
        if (mark.value > 0f) drawRect(currentValueOf(LocalContentColor), alpha = MARK_ALPHA * mark.value)
    }

    private companion object {
        const val MARK_IN_MILLIS = 200
        const val MARK_HOLD_MILLIS = 900L
        const val MARK_OUT_MILLIS = 600
        const val MARK_ALPHA = 0.16f
    }
}

/** Some rows add to their label: "Act as an Apple device (requires root)", "Own Voice Amplification · 50%". */
private fun SettingsSearchTarget.names(row: String) =
    row == label || row.startsWith("$label (") || row.startsWith("$label · ")

/** A lazy list has no rows outside the viewport, so go through it until the target is placed. */
@Composable
internal fun ScrollToSettingsSearchTarget(state: LazyListState) {
    val target = LocalSettingsSearchTarget.current
    LaunchedEffect(target, state) {
        if (target == null) return@LaunchedEffect
        repeat(2) { withFrameNanos {} }
        if (target.reached) return@LaunchedEffect
        state.scrollToItem(0)
        withFrameNanos {}
        while (!target.reached && state.canScrollForward) {
            state.scrollBy(state.layoutInfo.viewportSize.height * 0.6f)
            withFrameNanos {}
        }
    }
}
