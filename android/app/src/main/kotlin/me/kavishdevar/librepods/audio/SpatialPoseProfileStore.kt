/* SPDX-License-Identifier: GPL-3.0-or-later */
package me.kavishdevar.librepods.audio

import android.content.Context
import android.content.SharedPreferences
import me.kavishdevar.librepods.core.bluetooth.MacAddress
import me.kavishdevar.librepods.core.devices.AirPodsModel
import me.kavishdevar.librepods.core.devices.AirPodsSpecs
import java.security.MessageDigest
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

internal data class SpatialPoseProfileKey(val macAddress: String, val rawRole: List<Int>,
    val modelNumber: String, val firmware: String, val formatVersion: Int = 1) {
    // Keep the entire role in the runtime key. Only the stored Pro 3 mounting basis
    // survives changes to Secondary Connected and Quickdisconnect Enabled.
    val persistedRole: List<Int> get() {
        val knownFlags = rawRole.size == 4 && rawRole[2] in 0..1 && rawRole[3] in 0..1
        return if (knownFlags && spatialPoseModelIdentity(modelNumber) == AirPodsModel.AIRPODS_PRO_3.name)
            rawRole.take(2) else rawRole
    }
}

internal fun spatialPoseModelIdentity(modelNumber: String): String =
    if (modelNumber in AirPodsSpecs.getSpec(AirPodsModel.AIRPODS_PRO_3).modelNumbers)
        AirPodsModel.AIRPODS_PRO_3.name else modelNumber

/** Private basis only; loading never starts a stream or restores a clock epoch.
 * Matching source identity does not prove the fit is unchanged after reinsertion; guided recalibration remains available.
 */
internal class SpatialPoseProfileStore(private val preferences: SharedPreferences) {
    constructor(context: Context) : this(context.applicationContext.getSharedPreferences("spatial_pose_profiles", Context.MODE_PRIVATE))

    fun save(key: SpatialPoseProfileKey, profile: SpatialPoseProfile): Boolean = runCatching {
        val identity = identity(key) ?: return false
        val basis = SpatialPoseProfile.fromBasis(profile.headFromRaw) ?: return false
        val value = JSONObject().put("version", 1).put("key", identity)
            .put("head_from_raw", JSONArray(basis.headFromRaw.map { JSONArray(it) }))
        val editor = preferences.edit().putString(storageKey(identity), value.toString())
        legacyIdentities(key).forEach { editor.remove(storageKey(it)) }
        editor.commit()
    }.getOrDefault(false)

    private class Slot(val identity: JSONObject, val name: String) {
        var text: String? = null
        var decoded: SpatialPoseProfile? = null

        fun read(preferences: SharedPreferences): SpatialPoseProfile? {
            val current = preferences.getString(name, null)
            if (current != text) {
                decoded = runCatching { decode(current, identity) }.getOrNull()
                text = current
            }
            return decoded
        }
    }

    private var cachedKey: SpatialPoseProfileKey? = null
    private var slots = emptyList<Slot>()

    @Synchronized fun load(key: SpatialPoseProfileKey): SpatialPoseProfile? = runCatching {
        if (key != cachedKey) {
            val identity = identity(key) ?: return null
            slots = (listOf(identity) + legacyIdentities(key)).map { Slot(it, storageKey(it)) }
            cachedKey = key
        }
        val canonical = slots.first()
        if (preferences.contains(canonical.name)) return canonical.read(preferences)
        var profile: SpatialPoseProfile? = null
        for (i in 1 until slots.size) {
            val candidate = runCatching { slots[i].read(preferences) }.getOrNull() ?: continue
            if (profile != null && profile.headFromRaw != candidate.headFromRaw) return null
            profile = candidate
        }
        profile
    }.getOrNull()

    private fun legacyIdentities(key: SpatialPoseProfileKey): List<JSONObject> {
        val model = AirPodsModel.AIRPODS_PRO_3
        if (spatialPoseModelIdentity(key.modelNumber) != model.name) return emptyList()
        val aliases = AirPodsSpecs.getSpec(model).modelNumbers
        val role = key.persistedRole
        if (role == key.rawRole) return aliases.mapNotNull { identity(key, it) }
        // Earlier installations may hold several flag variants. Only an unambiguous
        // validated basis may be reused until the user saves a new calibration.
        return buildList {
            for (secondary in 0..1) for (quickDisconnect in 0..1) {
                val oldRole = role + secondary + quickDisconnect
                for (alias in aliases + model.name) identity(key, alias, oldRole)?.let(::add)
            }
        }
    }

    private fun identity(key: SpatialPoseProfileKey, modelIdentity: String = spatialPoseModelIdentity(key.modelNumber),
                         role: List<Int> = key.persistedRole): JSONObject? {
        if (key.formatVersion != 1 || key.rawRole.size !in 1..64 || key.rawRole.first() !in 1..2 ||
            key.rawRole.any { it !in 0..255 } || key.modelNumber.isBlank() || key.firmware.isBlank() ||
            key.modelNumber.length > 256 || key.firmware.length > 256) return null
        val address = runCatching { MacAddress(key.macAddress).value.uppercase(Locale.ROOT) }.getOrNull() ?: return null
        if (address in setOf("00:00:00:00:00:00", "FF:FF:FF:FF:FF:FF")) return null
        val format = if (role.size < key.rawRole.size) 2 else key.formatVersion
        return JSONObject().put("mac", address).put("role", JSONArray(role))
            .put("model_number", modelIdentity).put("firmware", key.firmware).put("format", format)
    }

    @OptIn(ExperimentalStdlibApi::class)
    private fun storageKey(identity: JSONObject): String = MessageDigest.getInstance("SHA-256")
        .digest(identity.toString().toByteArray(Charsets.UTF_8)).toHexString()
}

private fun decode(text: String?, identity: JSONObject): SpatialPoseProfile? {
    if (text == null) return null
    val value = JSONObject(text)
    if (value.opt("version") != 1 || value.optJSONObject("key")?.toString() != identity.toString()) return null
    val rows = value.getJSONArray("head_from_raw")
    if (rows.length() != 3) return null
    val basis = (0..2).map { row ->
        val entries = rows.getJSONArray(row)
        if (entries.length() != 3) return null
        (0..2).map { column -> (entries.get(column) as? Number)?.toDouble() ?: return null }
    }
    return SpatialPoseProfile.fromBasis(basis)
}
