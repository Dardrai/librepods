/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.core.bluetooth.aacp

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn

/** Publishes role changes without taking the socket monitor. The catalog belongs to that monitor. */
internal class StemRoute(private val now: () -> Long, private val stopProbe: () -> Unit) {
    val stems = StemReports()
    data class Primary(
        val generation: Long,
        val switching: Boolean,
        val inCase: Boolean = false,
        val catalogGeneration: Long = generation,
        val role: Int? = null,
    )
    @Volatile var primary = Primary(0, false)
        private set
    var catalogPrimary = primary
        private set
    var refreshAfter = 0L

    // Only the AACP publication lock writes primary. Never take the sensor monitor here.
    // Revoke the binding immediately, including for a writer still waiting on the socket.
    fun retireStemProvider() = changePrimary(switching = true)

    fun stemPrimarySettled(changed: Boolean = false) {
        if (changed || primary.switching) changePrimary(switching = false)
    }

    // The first explicit role may arrive after discovery. Preserve the catalog, discard unlabeled samples.
    fun setRole(role: Int?) {
        val known = role?.takeIf { it in 1..2 }
        if (primary.role != known) primary = primary.copy(role = known)
    }

    private fun changePrimary(switching: Boolean) {
        primary = Primary(primary.generation + 1, switching, primary.inCase)
        stopProbe()
    }

    // A case transition expires confirmations even if both edges occur between UI samples.
    // Keep the same catalog so a running test can undo its writes on the original peer.
    fun setStemInCase(value: Boolean) {
        val current = primary
        if (current.inCase == value) return
        primary = current.copy(generation = current.generation + 1, inCase = value)
        if (value) stopProbe()
    }

    // Serialized with input and snapshots. No old descriptor or reading follows the new primary.
    fun sync(descriptorsRequested: Boolean) {
        val current = primary
        if (catalogPrimary === current) return
        if (catalogPrimary.catalogGeneration == current.catalogGeneration) {
            stems.spl.clearSamples()
            stems.clearSamples()
        } else {
            stems.clearForPrimary()
            refreshAfter = if (!current.switching && descriptorsRequested) now() + 500L else 0L
        }
        catalogPrimary = current
    }

    fun reading(suspended: Boolean, allowed: () -> Boolean): StemTelemetry {
        val sample = when {
            suspended || catalogPrimary.inCase -> StemTelemetry(discovery = StemDiscovery.SUSPENDED)
            catalogPrimary.switching -> StemTelemetry(discovery = StemDiscovery.RETIRED)
            !allowed() -> StemTelemetry()
            else -> stems.snapshot(now())
        }
        return sample.copy(primaryGeneration = catalogPrimary.generation, primaryRole = catalogPrimary.role)
    }

    fun observe(monitor: Any, reading: () -> StemTelemetry?, refresh: () -> Unit): Flow<StemTelemetry> = flow {
        synchronized(monitor) { stems.subscribe() }
        try {
            while (true) {
                val value = synchronized(monitor) { reading() } ?: break
                emit(value)
                refresh()
                delay(100)
            }
            emit(StemTelemetry())
        } finally {
            synchronized(monitor) { stems.unsubscribe() }
        }
    }.distinctUntilChanged().flowOn(Dispatchers.Default)
}
