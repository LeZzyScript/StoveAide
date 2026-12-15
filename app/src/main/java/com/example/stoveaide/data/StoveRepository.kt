package com.example.stoveaide.data

import android.util.Log
import com.example.stoveaide.models.NotificationItem
import com.example.stoveaide.models.StoveUsageLog
import com.google.firebase.database.DataSnapshot
import com.google.firebase.database.DatabaseError
import com.google.firebase.database.DatabaseReference
import com.google.firebase.database.ValueEventListener

/**
 * Per-user Firebase RTDB repository for Stove Usage Calendar logs and Notifications.
 * Stores each account's data under `users/{uid}/stoves/{stoveId}/...` so newly registered
 * accounts always start completely clean with zero leakage from other accounts or web demos.
 */
object StoveRepository {
    private const val TAG = "StoveRepository"
    const val DEFAULT_STOVE_ID = "STOVE-PH-8842"

    private val rtdbUsageLogs = mutableMapOf<String, StoveUsageLog>()
    private val rtdbNotifications = mutableMapOf<String, NotificationItem>()

    private var activeUsageLogsRef: DatabaseReference? = null
    private var activeUsageLogsListener: ValueEventListener? = null

    private var activeNotifsRef: DatabaseReference? = null
    private var activeNotifsListener: ValueEventListener? = null

    private fun userScopedBasePath(stoveId: String): String {
        val uid = FirestoreManager.auth?.currentUser?.uid
        return if (!uid.isNullOrBlank()) {
            "users/$uid/stoves/$stoveId"
        } else {
            "stoves/$stoveId"
        }
    }

    /**
     * Clears in-memory caches and detaches active listeners (call on logout / account switch).
     */
    fun clearSessionCache() {
        activeUsageLogsListener?.let { activeUsageLogsRef?.removeEventListener(it) }
        activeUsageLogsListener = null
        activeUsageLogsRef = null

        activeNotifsListener?.let { activeNotifsRef?.removeEventListener(it) }
        activeNotifsListener = null
        activeNotifsRef = null

        rtdbUsageLogs.clear()
        rtdbNotifications.clear()
    }

    fun listenToUsageLogs(callback: (List<StoveUsageLog>) -> Unit) {
        listenToUsageLogs(DEFAULT_STOVE_ID, callback)
    }

    fun listenToUsageLogs(
        stoveId: String = DEFAULT_STOVE_ID,
        onUpdate: (List<StoveUsageLog>) -> Unit
    ) {
        activeUsageLogsListener?.let { activeUsageLogsRef?.removeEventListener(it) }
        rtdbUsageLogs.clear()

        val basePath = userScopedBasePath(stoveId)
        val ref = FirestoreManager.realtimeDatabase?.getReference("$basePath/usage_logs")
        if (ref == null) {
            onUpdate(emptyList())
            return
        }

        val listener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                rtdbUsageLogs.clear()
                for (child in snapshot.children) {
                    val log = parseUsageLogFromRtdb(child)
                    if (log.id.isNotBlank()) {
                        rtdbUsageLogs[log.id] = log
                    }
                }
                onUpdate(rtdbUsageLogs.values.sortedByDescending { it.timestamp })
            }

            override fun onCancelled(error: DatabaseError) {
                Log.w(TAG, "RTDB listenToUsageLogs error: ${error.message}")
            }
        }
        activeUsageLogsRef = ref
        activeUsageLogsListener = listener
        ref.addValueEventListener(listener)
    }

    fun listenToNotifications(callback: (List<NotificationItem>) -> Unit) {
        listenToNotifications(DEFAULT_STOVE_ID, callback)
    }

    fun listenToNotifications(
        stoveId: String = DEFAULT_STOVE_ID,
        onUpdate: (List<NotificationItem>) -> Unit
    ) {
        activeNotifsListener?.let { activeNotifsRef?.removeEventListener(it) }
        rtdbNotifications.clear()

        val basePath = userScopedBasePath(stoveId)
        val ref = FirestoreManager.realtimeDatabase?.getReference("$basePath/notifications")
        if (ref == null) {
            onUpdate(emptyList())
            return
        }

        val listener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                rtdbNotifications.clear()
                for (child in snapshot.children) {
                    val notif = parseNotificationFromRtdb(child)
                    if (notif.id.isNotBlank()) {
                        rtdbNotifications[notif.id] = notif
                    }
                }
                onUpdate(rtdbNotifications.values.sortedByDescending { it.timestamp })
            }

            override fun onCancelled(error: DatabaseError) {
                Log.w(TAG, "RTDB listenToNotifications error: ${error.message}")
            }
        }
        activeNotifsRef = ref
        activeNotifsListener = listener
        ref.addValueEventListener(listener)
    }

    fun addNotification(
        message: String,
        dateLabel: String = "Today",
        timeLabel: String = "Now",
        stoveId: String = DEFAULT_STOVE_ID,
        onComplete: (Boolean) -> Unit = {}
    ) {
        val fullDate = java.text.SimpleDateFormat("MMMM d, yyyy", java.util.Locale.ENGLISH)
            .format(java.util.Date())
        val notif = NotificationItem(
            id = "notif_${System.currentTimeMillis()}",
            dateLabel = dateLabel,
            fullDate = fullDate,
            timeLabel = timeLabel,
            message = message,
            timestamp = System.currentTimeMillis()
        )

        val basePath = userScopedBasePath(stoveId)
        val rtdbRef = FirestoreManager.realtimeDatabase?.getReference("$basePath/notifications/${notif.id}")
        if (rtdbRef != null) {
            rtdbRef.setValue(notif)
                .addOnSuccessListener { onComplete(true) }
                .addOnFailureListener { onComplete(false) }
        } else {
            onComplete(false)
        }
    }

    fun deleteUsageLog(
        logId: String,
        stoveId: String = DEFAULT_STOVE_ID,
        onComplete: (Boolean) -> Unit = {}
    ) {
        rtdbUsageLogs.remove(logId)
        val basePath = userScopedBasePath(stoveId)
        val rtdbRef = FirestoreManager.realtimeDatabase?.getReference("$basePath/usage_logs/$logId")
        if (rtdbRef != null) {
            rtdbRef.removeValue()
                .addOnSuccessListener { onComplete(true) }
                .addOnFailureListener { onComplete(false) }
        } else {
            onComplete(false)
        }
    }

    fun deleteNotification(
        notifId: String,
        stoveId: String = DEFAULT_STOVE_ID,
        onComplete: (Boolean) -> Unit = {}
    ) {
        rtdbNotifications.remove(notifId)
        val basePath = userScopedBasePath(stoveId)
        val rtdbRef = FirestoreManager.realtimeDatabase?.getReference("$basePath/notifications/$notifId")
        if (rtdbRef != null) {
            rtdbRef.removeValue()
                .addOnSuccessListener { onComplete(true) }
                .addOnFailureListener { onComplete(false) }
        } else {
            onComplete(false)
        }
    }

    fun deleteUsageLogsBatch(
        logIds: Collection<String>,
        stoveId: String = DEFAULT_STOVE_ID,
        onComplete: (Boolean) -> Unit = {}
    ) {
        if (logIds.isEmpty()) {
            onComplete(true)
            return
        }
        logIds.forEach { rtdbUsageLogs.remove(it) }
        val deletions = logIds.associateWith<String, Any?> { null }
        val basePath = userScopedBasePath(stoveId)
        val rtdbRef = FirestoreManager.realtimeDatabase?.getReference("$basePath/usage_logs")
        if (rtdbRef != null) {
            rtdbRef.updateChildren(deletions)
                .addOnSuccessListener { onComplete(true) }
                .addOnFailureListener { onComplete(false) }
        } else {
            onComplete(false)
        }
    }

    fun markLatestAlertsAsMonitored(
        stoveId: String = DEFAULT_STOVE_ID,
        onComplete: (Int) -> Unit = {}
    ) {
        val basePath = userScopedBasePath(stoveId)
        val rtdbRef = FirestoreManager.realtimeDatabase?.getReference("$basePath/notifications")
        if (rtdbRef == null) {
            onComplete(0)
            return
        }
        val monitoredTime = java.text.SimpleDateFormat("h:mm a", java.util.Locale.getDefault())
            .format(java.util.Date())

        rtdbRef.get().addOnSuccessListener { snapshot ->
            val updates = mutableMapOf<String, Any>()
            var updatedCount = 0
            for (child in snapshot.children) {
                val id = child.key ?: continue
                val alreadyMonitored = child.child("monitored").getValue(Boolean::class.java) ?: false
                val msg = (child.child("message").getValue(String::class.java) ?: "").lowercase()
                val isOfflineNotice = msg.contains("offline") || msg.contains("disconnected") || msg.contains("unreachable")
                if (!alreadyMonitored && !isOfflineNotice) {
                    updates["$id/monitored"] = true
                    updates["$id/monitoredAt"] = monitoredTime
                    updatedCount++
                }
            }
            if (updates.isNotEmpty()) {
                rtdbRef.updateChildren(updates)
                    .addOnSuccessListener { onComplete(updatedCount) }
                    .addOnFailureListener { onComplete(0) }
            } else {
                onComplete(0)
            }
        }.addOnFailureListener {
            onComplete(0)
        }
    }

    fun deleteNotificationsBatch(
        notifIds: Collection<String>,
        stoveId: String = DEFAULT_STOVE_ID,
        onComplete: (Boolean) -> Unit = {}
    ) {
        if (notifIds.isEmpty()) {
            onComplete(true)
            return
        }
        notifIds.forEach { rtdbNotifications.remove(it) }
        val deletions = notifIds.associateWith<String, Any?> { null }
        val basePath = userScopedBasePath(stoveId)
        val rtdbRef = FirestoreManager.realtimeDatabase?.getReference("$basePath/notifications")
        if (rtdbRef != null) {
            rtdbRef.updateChildren(deletions)
                .addOnSuccessListener { onComplete(true) }
                .addOnFailureListener { onComplete(false) }
        } else {
            onComplete(false)
        }
    }

    fun addUsageLog(
        log: StoveUsageLog,
        onComplete: (Boolean) -> Unit = {}
    ) {
        val stoveId = log.stoveId.ifBlank { DEFAULT_STOVE_ID }
        val basePath = userScopedBasePath(stoveId)
        val rtdbRef = FirestoreManager.realtimeDatabase?.getReference("$basePath/usage_logs/${log.id}")
        if (rtdbRef != null) {
            rtdbRef.setValue(log)
                .addOnSuccessListener { onComplete(true) }
                .addOnFailureListener { onComplete(false) }
        } else {
            onComplete(false)
        }
    }

    private fun parseUsageLogFromRtdb(child: DataSnapshot): StoveUsageLog {
        val id = child.child("id").getValue(String::class.java) ?: child.key ?: ""
        val dateLabel = child.child("dateLabel").getValue(String::class.java) ?: ""
        val dateShort = child.child("dateShort").getValue(String::class.java) ?: ""
        val section = child.child("section").getValue(String::class.java) ?: "Today"
        val status = child.child("status").getValue(String::class.java) ?: "Safe"
        val startTime = child.child("startTime").getValue(String::class.java) ?: ""
        val endTime = child.child("endTime").getValue(String::class.java) ?: ""
        val durationMinutes = (child.child("durationMinutes").value as? Number)?.toInt() ?: 0
        val summarySentence = child.child("summarySentence").getValue(String::class.java) ?: ""
        val burnerLevel = (child.child("burnerLevel").value as? Number)?.toFloat() ?: 5.0f
        val burnerTemp = (child.child("burnerTemperature").value as? Number)?.toFloat() ?: 5.0f
        val gasTemp = (child.child("gasTemperature").value as? Number)?.toFloat() ?: 4.0f
        val flameScore = (child.child("flameBehavior").value as? Number)?.toFloat() ?: 3.0f
        val timestamp = (child.child("timestamp").value as? Number)?.toLong() ?: System.currentTimeMillis()
        val stoveId = child.child("stoveId").getValue(String::class.java) ?: DEFAULT_STOVE_ID

        return StoveUsageLog(
            id = id,
            dateLabel = dateLabel,
            dateShort = dateShort,
            section = section,
            status = status,
            startTime = startTime,
            endTime = endTime,
            durationMinutes = durationMinutes,
            summarySentence = summarySentence,
            burnerLevel = burnerLevel,
            burnerTemperature = burnerTemp,
            gasTemperature = gasTemp,
            flameBehavior = flameScore,
            timestamp = timestamp,
            stoveId = stoveId
        )
    }

    private fun parseNotificationFromRtdb(child: DataSnapshot): NotificationItem {
        val id = child.child("id").getValue(String::class.java) ?: child.key ?: ""
        val dateLabel = child.child("dateLabel").getValue(String::class.java) ?: "Today"
        val fullDate = child.child("fullDate").getValue(String::class.java) ?: ""
        val timeLabel = child.child("timeLabel").getValue(String::class.java) ?: "Now"
        val message = child.child("message").getValue(String::class.java) ?: ""
        val timestamp = (child.child("timestamp").value as? Number)?.toLong() ?: System.currentTimeMillis()
        val monitored = child.child("monitored").getValue(Boolean::class.java) ?: false
        val monitoredAt = child.child("monitoredAt").getValue(String::class.java) ?: ""

        return NotificationItem(
            id = id,
            dateLabel = dateLabel,
            fullDate = fullDate,
            timeLabel = timeLabel,
            message = message,
            timestamp = timestamp,
            monitored = monitored,
            monitoredAt = monitoredAt
        )
    }
}
