package com.example.stoveaide.data

import android.content.Context
import com.example.stoveaide.models.DeviceWifiState
import com.example.stoveaide.models.DiscoveredEsp32
import com.example.stoveaide.models.StoveProfile
import com.example.stoveaide.models.WifiNetworkEntry
import org.json.JSONArray
import org.json.JSONObject

/**
 * Manages multiple Stove Profiles per user (persisted locally + synced to RTDB)
 * and discovers active StoveAide ESP32 devices from RTDB `/devices`.
 *
 * For demo purposes, multiple stove profiles are allowed to bind to the same ESP32 deviceId.
 */
object StoveProfileManager {

    private const val PREFS_NAME = "stove_profiles_prefs"
    private const val KEY_PROFILES_PREFIX = "profiles_json_"
    private const val KEY_ACTIVE_PREFIX = "active_profile_id_"
    private const val ONLINE_WINDOW_SECONDS = 45L

    private fun currentUserScope(context: Context): String {
        val uid = FirestoreManager.auth?.currentUser?.uid
        if (!uid.isNullOrBlank()) return uid
        val email = LocalAuthManager(context).getCurrentEmail()
        if (!email.isNullOrBlank()) {
            return email.trim().lowercase().replace(".", "_").replace("@", "_at_")
        }
        return "guest"
    }

    private fun profilesKey(context: Context): String = "$KEY_PROFILES_PREFIX${currentUserScope(context)}"
    private fun activeKey(context: Context): String = "$KEY_ACTIVE_PREFIX${currentUserScope(context)}"

    private fun defaultProfile(): StoveProfile = StoveProfile(
        id = "stove_default_1",
        name = "Main Kitchen",
        deviceId = StoveRepository.DEFAULT_STOVE_ID,
        alertThresholdMinutes = 60,
        createdAt = 0L
    )

    fun getProfiles(context: Context): List<StoveProfile> {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(profilesKey(context), null)
        if (raw.isNullOrBlank()) {
            val initial = listOf(defaultProfile())
            saveProfilesLocal(context, initial)
            return initial
        }

        val list = mutableListOf<StoveProfile>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                list.add(
                    StoveProfile(
                        id = obj.optString("id", "stove_$i"),
                        name = obj.optString("name", "Stove ${i + 1}"),
                        deviceId = obj.optString("deviceId", StoveRepository.DEFAULT_STOVE_ID),
                        alertThresholdMinutes = obj.optInt("alertThresholdMinutes", 60).coerceAtLeast(1),
                        createdAt = obj.optLong("createdAt", System.currentTimeMillis())
                    )
                )
            }
        } catch (_: Exception) {
        }

        if (list.isEmpty()) {
            val initial = listOf(defaultProfile())
            saveProfilesLocal(context, initial)
            return initial
        }
        return list
    }

    fun getActiveProfile(context: Context): StoveProfile {
        val profiles = getProfiles(context)
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val activeId = prefs.getString(activeKey(context), null)
        return profiles.firstOrNull { it.id == activeId } ?: profiles.first()
    }

    fun setActiveProfile(context: Context, profileId: String): StoveProfile {
        val profiles = getProfiles(context)
        val chosen = profiles.firstOrNull { it.id == profileId } ?: profiles.first()
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(activeKey(context), chosen.id)
            .apply()
        syncProfilesToRtdb(context, profiles, chosen.id)
        syncThresholdToStoveNode(chosen.deviceId, chosen.alertThresholdMinutes)
        return chosen
    }

    fun addProfile(
        context: Context,
        name: String,
        deviceId: String,
        alertThresholdMinutes: Int
    ): StoveProfile {
        val profiles = getProfiles(context).toMutableList()
        val safeMinutes = alertThresholdMinutes.coerceAtLeast(1)
        val newProfile = StoveProfile(
            id = "stove_${System.currentTimeMillis()}",
            name = name.trim().ifBlank { "Stove ${profiles.size + 1}" },
            deviceId = deviceId.trim().ifBlank { StoveRepository.DEFAULT_STOVE_ID },
            alertThresholdMinutes = safeMinutes,
            createdAt = System.currentTimeMillis()
        )
        profiles.add(newProfile)
        saveProfilesLocal(context, profiles)
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(activeKey(context), newProfile.id)
            .apply()
        syncProfilesToRtdb(context, profiles, newProfile.id)
        syncThresholdToStoveNode(newProfile.deviceId, newProfile.alertThresholdMinutes)
        return newProfile
    }

    fun updateProfileAlertThreshold(
        context: Context,
        profileId: String,
        alertThresholdMinutes: Int
    ): StoveProfile {
        val safeMinutes = alertThresholdMinutes.coerceAtLeast(1)
        val profiles = getProfiles(context).map { p ->
            if (p.id == profileId) p.copy(alertThresholdMinutes = safeMinutes) else p
        }
        saveProfilesLocal(context, profiles)
        val updated = profiles.firstOrNull { it.id == profileId } ?: profiles.first()
        syncProfilesToRtdb(context, profiles, getActiveProfile(context).id)
        syncThresholdToStoveNode(updated.deviceId, updated.alertThresholdMinutes)
        return updated
    }

    fun formatDurationLabel(minutes: Int): String {
        return when {
            minutes < 60 -> "$minutes min"
            minutes % 60 == 0 -> {
                val hrs = minutes / 60
                "$hrs ${if (hrs == 1) "hr" else "hrs"}"
            }
            else -> "${minutes / 60}h ${minutes % 60}m"
        }
    }

    private fun syncThresholdToStoveNode(deviceId: String, minutes: Int) {
        val updates = mapOf<String, Any>("maxAlertMinutes" to minutes)
        FirestoreManager.realtimeDatabase?.getReference("stoves/$deviceId")?.updateChildren(updates)
        FirestoreManager.realtimeDatabase?.getReference("devices/$deviceId/telemetry")?.updateChildren(updates)
    }

    fun removeProfile(context: Context, profileId: String): Boolean {
        val profiles = getProfiles(context).toMutableList()
        if (profiles.size <= 1) return false
        val removed = profiles.removeAll { it.id == profileId }
        if (!removed) return false
        saveProfilesLocal(context, profiles)
        val active = getActiveProfile(context)
        syncProfilesToRtdb(context, profiles, active.id)
        return true
    }

    /**
     * Scans Firebase RTDB `/devices` for active StoveAide ESP32 modules.
     * Identifies StoveAide hardware via `status/product == "StoveAide"`,
     * `deviceId` starting with `"STOVE-"`, or presence of StoveAide telemetry/gpioPin.
     */
    fun discoverActiveStoveAideDevices(
        onResult: (List<DiscoveredEsp32>) -> Unit,
        onError: (String) -> Unit = {}
    ) {
        val rtdb = FirestoreManager.realtimeDatabase
        if (rtdb == null) {
            onError("Realtime Database unavailable.")
            return
        }

        rtdb.getReference("devices").get()
            .addOnSuccessListener { snapshot ->
                val nowSeconds = System.currentTimeMillis() / 1000L
                val found = mutableListOf<DiscoveredEsp32>()

                for (child in snapshot.children) {
                    val deviceId = child.key ?: continue
                    val statusNode = child.child("status")
                    val product = statusNode.child("product").getValue(String::class.java) ?: ""
                    val hasTelemetry = child.child("telemetry").exists()
                    val hasGpioPin = statusNode.child("gpioPin").exists()

                    val isStoveAideDevice =
                        product.equals("StoveAide", ignoreCase = true) ||
                        deviceId.startsWith("STOVE-", ignoreCase = true) ||
                        hasTelemetry ||
                        hasGpioPin

                    if (!isStoveAideDevice) continue

                    val devStatus = statusNode.child("deviceStatus").getValue(String::class.java) ?: "OFFLINE"
                    val ipAddress = statusNode.child("ipAddress").getValue(String::class.java) ?: ""
                    val wifiSsid = statusNode.child("wifiSsid").getValue(String::class.java) ?: ""
                    val lastHeartbeat = (statusNode.child("lastHeartbeat").value as? Number)?.toLong() ?: 0L
                    val isFresh = lastHeartbeat > 0L && (nowSeconds - lastHeartbeat) in 0..ONLINE_WINDOW_SECONDS
                    val isOnline = devStatus.equals("ONLINE", ignoreCase = true) && isFresh

                    found.add(
                        DiscoveredEsp32(
                            deviceId = deviceId,
                            product = product.ifBlank { "StoveAide" },
                            ipAddress = ipAddress,
                            wifiSsid = wifiSsid,
                            deviceStatus = if (isOnline) "ONLINE" else devStatus,
                            lastHeartbeat = lastHeartbeat,
                            isOnline = isOnline
                        )
                    )
                }

                // Online devices first, then by deviceId
                found.sortWith(compareByDescending<DiscoveredEsp32> { it.isOnline }.thenBy { it.deviceId })
                onResult(found)
            }
            .addOnFailureListener { e ->
                onError(e.localizedMessage ?: "Failed to scan active ESP32 devices.")
            }
    }

    private fun sanitizeWifiKey(ssid: String): String =
        ssid.trim().lowercase()
            .replace(".", "_")
            .replace("#", "_")
            .replace("$", "_")
            .replace("[", "_")
            .replace("]", "_")
            .replace("/", "_")
            .replace(" ", "_")

    fun fetchDeviceWifiState(
        deviceId: String,
        onResult: (DeviceWifiState) -> Unit,
        onError: (String) -> Unit = {}
    ) {
        val rtdb = FirestoreManager.realtimeDatabase
        if (rtdb == null) {
            onError("Realtime Database unavailable.")
            return
        }

        rtdb.getReference("devices/$deviceId").get()
            .addOnSuccessListener { snapshot ->
                val nowSeconds = System.currentTimeMillis() / 1000L
                val statusNode = snapshot.child("status")
                val connectedSsid = statusNode.child("wifiSsid").getValue(String::class.java) ?: ""
                val ipAddress = statusNode.child("ipAddress").getValue(String::class.java) ?: ""
                val devStatus = statusNode.child("deviceStatus").getValue(String::class.java) ?: "OFFLINE"
                val lastHeartbeat = (statusNode.child("lastHeartbeat").value as? Number)?.toLong() ?: 0L
                val isOnline = devStatus.equals("ONLINE", ignoreCase = true) &&
                    lastHeartbeat > 0L && (nowSeconds - lastHeartbeat) in 0..ONLINE_WINDOW_SECONDS

                val networks = mutableListOf<WifiNetworkEntry>()
                for (child in snapshot.child("wifi_config/networks").children) {
                    val ssid = child.child("ssid").getValue(String::class.java) ?: continue
                    val password = child.child("password").getValue(String::class.java) ?: ""
                    val addedAt = (child.child("addedAt").value as? Number)?.toLong() ?: 0L
                    if (ssid.isNotBlank()) {
                        networks.add(
                            WifiNetworkEntry(
                                id = child.key ?: sanitizeWifiKey(ssid),
                                ssid = ssid,
                                password = password,
                                addedAt = addedAt
                            )
                        )
                    }
                }
                networks.sortByDescending { it.addedAt }

                onResult(
                    DeviceWifiState(
                        connectedSsid = connectedSsid,
                        ipAddress = ipAddress,
                        isOnline = isOnline,
                        savedNetworks = networks
                    )
                )
            }
            .addOnFailureListener { e ->
                onError(e.localizedMessage ?: "Failed to load ESP32 Wi-Fi state.")
            }
    }

    fun addDeviceWifiNetwork(
        deviceId: String,
        ssid: String,
        password: String,
        onComplete: (Boolean, String?) -> Unit = { _, _ -> }
    ) {
        val cleanSsid = ssid.trim()
        if (cleanSsid.isEmpty()) {
            onComplete(false, "Wi-Fi / Hotspot SSID cannot be empty.")
            return
        }
        val rtdb = FirestoreManager.realtimeDatabase
        if (rtdb == null) {
            onComplete(false, "Realtime Database unavailable.")
            return
        }
        val key = sanitizeWifiKey(cleanSsid)
        val payload = mapOf(
            "ssid" to cleanSsid,
            "password" to password,
            "addedAt" to System.currentTimeMillis()
        )
        rtdb.getReference("devices/$deviceId/wifi_config/networks/$key")
            .setValue(payload)
            .addOnSuccessListener { onComplete(true, null) }
            .addOnFailureListener { e -> onComplete(false, e.localizedMessage) }
    }

    fun removeDeviceWifiNetwork(
        deviceId: String,
        networkId: String,
        onComplete: (Boolean) -> Unit = {}
    ) {
        val rtdb = FirestoreManager.realtimeDatabase
        if (rtdb == null) {
            onComplete(false)
            return
        }
        rtdb.getReference("devices/$deviceId/wifi_config/networks/$networkId")
            .removeValue()
            .addOnSuccessListener { onComplete(true) }
            .addOnFailureListener { onComplete(false) }
    }

    private fun saveProfilesLocal(context: Context, profiles: List<StoveProfile>) {
        val arr = JSONArray()
        profiles.forEach { p ->
            arr.put(
                JSONObject().apply {
                    put("id", p.id)
                    put("name", p.name)
                    put("deviceId", p.deviceId)
                    put("alertThresholdMinutes", p.alertThresholdMinutes)
                    put("createdAt", p.createdAt)
                }
            )
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(profilesKey(context), arr.toString())
            .apply()
    }

    private fun syncProfilesToRtdb(
        context: Context,
        profiles: List<StoveProfile>,
        activeId: String
    ) {
        val uid = FirestoreManager.auth?.currentUser?.uid
        val localEmail = LocalAuthManager(context).getCurrentEmail()
        val userKey = when {
            !uid.isNullOrBlank() -> uid
            !localEmail.isNullOrBlank() -> localEmail.trim().lowercase()
                .replace(".", "_").replace("@", "_at_")
            else -> return
        }

        val rtdb = FirestoreManager.realtimeDatabase ?: return
        val profilesMap = profiles.associate { p ->
            p.id to mapOf(
                "id" to p.id,
                "name" to p.name,
                "deviceId" to p.deviceId,
                "alertThresholdMinutes" to p.alertThresholdMinutes,
                "createdAt" to p.createdAt
            )
        }
        val activeDeviceId = profiles.firstOrNull { it.id == activeId }?.deviceId
            ?: StoveRepository.DEFAULT_STOVE_ID

        rtdb.getReference("users/$userKey").updateChildren(
            mapOf(
                "stoveProfiles" to profilesMap,
                "activeStoveProfileId" to activeId,
                "stoveDeviceId" to activeDeviceId
            )
        )
    }
}
