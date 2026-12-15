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
    val deviceStatus: String = "OFFLINE",
    val lastHeartbeat: Long = 0L,
    val isOnline: Boolean = false
)
