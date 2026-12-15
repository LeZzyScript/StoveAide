package com.example.stoveaide.models

import java.io.Serializable

data class StoveProfile(
    val id: String = "default_stove",
    val name: String = "Main Kitchen",
    val deviceId: String = "STOVE-PH-8842",
    val alertThresholdMinutes: Int = 60,
    val createdAt: Long = System.currentTimeMillis()
) : Serializable

data class DiscoveredEsp32(
    val deviceId: String = "",
    val product: String = "StoveAide",
    val ipAddress: String = "",
    val wifiSsid: String = "",
    val deviceStatus: String = "OFFLINE",
    val lastHeartbeat: Long = 0L,
    val isOnline: Boolean = false
)

data class WifiNetworkEntry(
    val id: String = "",
    val ssid: String = "",
    val password: String = "",
    val addedAt: Long = System.currentTimeMillis()
)

data class DeviceWifiState(
    val connectedSsid: String = "",
    val ipAddress: String = "",
    val isOnline: Boolean = false,
    val savedNetworks: List<WifiNetworkEntry> = emptyList()
)
