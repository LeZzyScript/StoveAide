package com.example.stoveaide.utils

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.example.stoveaide.views.MainActivity
import com.example.stoveaide.R
import com.example.stoveaide.data.FirestoreManager
import com.example.stoveaide.data.StoveRepository
import com.example.stoveaide.models.StoveData
import com.google.firebase.database.DataSnapshot
import com.google.firebase.database.DatabaseError
import com.google.firebase.database.ValueEventListener
import com.google.firebase.firestore.ListenerRegistration
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object StoveNotificationHelper {

    const val CHANNEL_ID = "stove_safety_alerts_channel"
    const val EXTRA_OPEN_MONITORING_SHEET = "extra_open_monitoring_sheet"
    const val EXTRA_ALERT_TITLE = "extra_alert_title"
    const val EXTRA_ALERT_MESSAGE = "extra_alert_message"
    private const val CHANNEL_NAME = "Stove Safety Alerts"
    private const val NOTIFICATION_ID = 1001
    private const val TAG = "StoveNotificationHelper"

    private var isListening = false
    private var listenerRegistration: ListenerRegistration? = null
    private var rtdbValueListener: ValueEventListener? = null
    private var rtdbHeartbeatListener: ValueEventListener? = null
    private var activeStoveId: String = ""
    private var lastNotifiedTimestamp = 0L
    private var lastDurationNotifiedTimestamp = 0L
    private var lastDurationNotifiedHours = 0
    private var isAppInForeground = false
    private var lastAppOpenTimestamp = System.currentTimeMillis()
    private var lastRecordedMinutes = -1
    private var lastRecordedTemp = -1f
    private var lastRecordedGas = -1
    private var hasReceivedInitialSnapshot = false
    private var configuredAlertThresholdMinutes = 60

    // Real-time ESP32 offline watchdog state
    private const val OFFLINE_TIMEOUT_SECONDS = 18L
    private val watchdogHandler = Handler(Looper.getMainLooper())
    private var watchdogRunnable: Runnable? = null
    private var lastEsp32HeartbeatEpoch = 0L
    private var wasEsp32Online = false
    private var hasNotifiedEsp32Offline = false
    private var foregroundAlertListener: ((title: String, message: String, telemetrySummary: String) -> Unit)? = null

    fun setForegroundAlertListener(listener: ((title: String, message: String, telemetrySummary: String) -> Unit)?) {
        foregroundAlertListener = listener
    }

    fun setAlertThresholdMinutes(minutes: Int) {
        configuredAlertThresholdMinutes = minutes.coerceAtLeast(1)
        lastDurationNotifiedHours = 0
        lastDurationNotifiedTimestamp = 0L
    }

    fun onAppForegrounded() {
        isAppInForeground = true
        lastAppOpenTimestamp = System.currentTimeMillis()
    }

    fun onAppBackgrounded() {
        isAppInForeground = false
    }

    fun initNotificationChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                CHANNEL_NAME,
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Critical alerts for stove overheat, gas leaks, and unattended cooking"
                enableVibration(true)
                setShowBadge(true)
            }

            val notificationManager =
                context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            notificationManager?.createNotificationChannel(channel)
        }
    }

    fun showSystemNotification(
        context: Context,
        title: String = "Stove Safety Alert",
        message: String = "Are you still using your stove?",
        openMonitoringSheet: Boolean = true
    ) {
        initNotificationChannel(context)

        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_MONITORING_SHEET, openMonitoringSheet)
            putExtra(EXTRA_ALERT_TITLE, title)
            putExtra(EXTRA_ALERT_MESSAGE, message)
        }

        val pendingIntent = PendingIntent.getActivity(
            context,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        )

        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_shield)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)

        try {
            val notificationManager = NotificationManagerCompat.from(context)
            notificationManager.notify(NOTIFICATION_ID, builder.build())
        } catch (e: SecurityException) {
            // POST_NOTIFICATIONS permission not granted yet
        }
    }

    /**
     * Start real-time Firestore listener that detects spikes and posts system notifications.
     */
    fun startRealtimeSpikeMonitor(context: Context, stoveId: String = StoveRepository.DEFAULT_STOVE_ID) {
        if (isListening) return

        isListening = true
        activeStoveId = stoveId

        // 1. Listen to Realtime Database (instant alerts when web demo or ESP32 reports dangerous values)
        val rtdbListener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                if (snapshot.exists()) {
                    val stoveData = FirestoreManager.parseStoveDataFromRtdb(snapshot, stoveId)
                    checkForActivitySpikes(context.applicationContext, stoveId, stoveData)
                }
            }

            override fun onCancelled(error: DatabaseError) {
                Log.w(TAG, "RTDB spike monitor error: ${error.message}")
            }
        }
        rtdbValueListener = rtdbListener
        FirestoreManager.realtimeDatabase?.getReference("stoves/$stoveId")?.addValueEventListener(rtdbListener)

        // 1b. Listen to ESP32 heartbeat & run watchdog to detect sudden offline/unplug in real time
        val appCtx = context.applicationContext
        val hbListener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                val hb = (snapshot.value as? Number)?.toLong() ?: 0L
                lastEsp32HeartbeatEpoch = hb
                val nowSec = System.currentTimeMillis() / 1000L
                if (hb > 0L && (nowSec - hb) <= OFFLINE_TIMEOUT_SECONDS) {
                    wasEsp32Online = true
                    hasNotifiedEsp32Offline = false
                }
            }

            override fun onCancelled(error: DatabaseError) {
                Log.w(TAG, "RTDB heartbeat listener error: ${error.message}")
            }
        }
        rtdbHeartbeatListener = hbListener
        FirestoreManager.realtimeDatabase?.getReference("devices/$stoveId/status/lastHeartbeat")
            ?.addValueEventListener(hbListener)

        watchdogRunnable?.let { watchdogHandler.removeCallbacks(it) }
        val ticker = object : Runnable {
            override fun run() {
                if (!isListening) return
                val nowSec = System.currentTimeMillis() / 1000L
                val isStale = lastEsp32HeartbeatEpoch <= 0L || (nowSec - lastEsp32HeartbeatEpoch) > OFFLINE_TIMEOUT_SECONDS
                if (wasEsp32Online && isStale && !hasNotifiedEsp32Offline) {
                    hasNotifiedEsp32Offline = true
                    wasEsp32Online = false
                    val timeStr = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date())
                    val offlineMsg = "StoveAide sensor ($stoveId) disconnected — monitoring paused. Please check power or Wi-Fi."
                    showSystemNotification(appCtx, "Sensor Disconnected", offlineMsg, openMonitoringSheet = false)
                    StoveRepository.addNotification(
                        message = offlineMsg,
                        dateLabel = "Today",
                        timeLabel = timeStr,
                        stoveId = stoveId
                    )
                }
                watchdogHandler.postDelayed(this, 5000L)
            }
        }
        watchdogRunnable = ticker
        watchdogHandler.postDelayed(ticker, 5000L)

        // 2. Listen to Firestore
        val db = FirestoreManager.firestore
        if (db != null) {
            listenerRegistration = db.collection("stoves").document(stoveId)
                .addSnapshotListener { snapshot, error ->
                    if (error != null) {
                        Log.w(TAG, "Stove alert listener failed", error)
                        return@addSnapshotListener
                    }
                    if (snapshot == null || !snapshot.exists()) return@addSnapshotListener
                    val stoveData = snapshot.toObject(StoveData::class.java) ?: return@addSnapshotListener
                    checkForActivitySpikes(context.applicationContext, stoveId, stoveData)
                }
        }
    }

    /**
     * Stop the spike monitor. Call this on logout to prevent crashes.
     */
    fun stopMonitoring() {
        listenerRegistration?.remove()
        listenerRegistration = null
        if (rtdbValueListener != null && activeStoveId.isNotBlank()) {
            FirestoreManager.realtimeDatabase?.getReference("stoves/$activeStoveId")
                ?.removeEventListener(rtdbValueListener!!)
            rtdbValueListener = null
        }
        if (rtdbHeartbeatListener != null && activeStoveId.isNotBlank()) {
            FirestoreManager.realtimeDatabase?.getReference("devices/$activeStoveId/status/lastHeartbeat")
                ?.removeEventListener(rtdbHeartbeatListener!!)
            rtdbHeartbeatListener = null
        }
        watchdogRunnable?.let { watchdogHandler.removeCallbacks(it) }
        watchdogRunnable = null
        lastEsp32HeartbeatEpoch = 0L
        wasEsp32Online = false
        hasNotifiedEsp32Offline = false
        activeStoveId = ""
        isListening = false
        lastNotifiedTimestamp = 0L
        lastDurationNotifiedTimestamp = 0L
        lastDurationNotifiedHours = 0
        lastRecordedMinutes = -1
        lastRecordedTemp = -1f
        lastRecordedGas = -1
        hasReceivedInitialSnapshot = false
    }

    private fun checkForActivitySpikes(context: Context, stoveId: String, data: StoveData) {
        // Record initial snapshot as baseline on fresh login/sign-up so stale RTDB values
        // do not immediately trigger false alerts when opening the app.
        if (!hasReceivedInitialSnapshot) {
            hasReceivedInitialSnapshot = true
            lastRecordedMinutes = data.activeMinutes
            lastRecordedTemp = data.temperatureCelsius
            lastRecordedGas = data.gasLevelPpm
            if (data.activeMinutes >= 120) {
                lastDurationNotifiedHours = data.activeMinutes / 60
                lastDurationNotifiedTimestamp = System.currentTimeMillis()
            }
            return
        }
        val now = System.currentTimeMillis()
        val timeFormat = SimpleDateFormat("h:mm a", Locale.getDefault())
        val timeStr = timeFormat.format(Date())

        var triggerAlert = false
        var alertMessage = "Are you still using your stove?"

        // 1. Temperature Spike Check (> 250°C or sudden jump) — Anomaly Alert
        if (data.temperatureCelsius >= 250f && (lastRecordedTemp < 250f || now - lastNotifiedTimestamp > 30000)) {
            triggerAlert = true
            alertMessage = "High heat spike detected (${data.temperatureCelsius.toInt()}°C). Are you still using your stove?"
        }

        // 2. Gas Leak / High PPM Check (> 400 PPM) — Anomaly Alert
        if (data.gasLevelPpm >= 400 && (lastRecordedGas < 400 || now - lastNotifiedTimestamp > 30000)) {
            triggerAlert = true
            alertMessage = "Elevated gas level detected (${data.gasLevelPpm} PPM). Are you still using your stove?"
        }

        // 3. Flameout Check (Valve open but flame not detected) — Anomaly Alert
        if (data.lpgValveOpen && !data.flameDetected && (now - lastNotifiedTimestamp > 30000)) {
            triggerAlert = true
            alertMessage = "Flameout detected with gas open! Are you still using your stove?"
        }

        // 4. Status Danger Check — Anomaly Alert
        if (data.status.equals("DANGEROUS", ignoreCase = true) && !triggerAlert && (now - lastNotifiedTimestamp > 30000)) {
            triggerAlert = true
            alertMessage = "Safety danger detected on your stove! Are you still using your stove?"
        }

        // 5. Activity Duration Check:
        // Uses the per-stove assigned alert threshold (saved in RTDB `maxAlertMinutes` / StoveProfile)
        // and repeats every interval (or every hour while app is backgrounded) if stove stays active.
        val thresholdMinutes = data.maxAlertMinutes.takeIf { it > 0 } ?: configuredAlertThresholdMinutes
        val isStoveActive = data.lpgValveOpen || data.flameDetected || data.temperatureCelsius > 60f
        if (data.activeMinutes >= thresholdMinutes && isStoveActive) {
            val intervalIndex = (data.activeMinutes / thresholdMinutes).coerceAtLeast(1)
            val repeatMillis = (thresholdMinutes.coerceAtMost(60)) * 60_000L
            val timeSinceLastDurationNotif = now - lastDurationNotifiedTimestamp

            val isFirstThresholdAlert = lastDurationNotifiedHours < 1
            val isNextIntervalReached = intervalIndex > lastDurationNotifiedHours
            val isIntervalElapsedClosed = !isAppInForeground && (timeSinceLastDurationNotif >= repeatMillis)

            if (isFirstThresholdAlert || isNextIntervalReached || isIntervalElapsedClosed) {
                triggerAlert = true
                val thresholdText = if (thresholdMinutes >= 60 && thresholdMinutes % 60 == 0) {
                    val h = thresholdMinutes / 60
                    "$h ${if (h == 1) "hour" else "hours"}"
                } else {
                    "$thresholdMinutes minutes"
                }
                alertMessage = "Your stove has been active for ${data.activeMinutes} minutes (limit: $thresholdText). Are you still using your stove?"
                lastDurationNotifiedHours = intervalIndex
                lastDurationNotifiedTimestamp = now
            }
        } else if (data.activeMinutes < thresholdMinutes) {
            lastDurationNotifiedHours = 0
            lastDurationNotifiedTimestamp = 0L
        }

        lastRecordedMinutes = data.activeMinutes
        lastRecordedTemp = data.temperatureCelsius
        lastRecordedGas = data.gasLevelPpm

        if (triggerAlert && (now - lastNotifiedTimestamp > 5000)) {
            lastNotifiedTimestamp = now
            // Fire system notification
            showSystemNotification(context, "Stove Safety Alert", alertMessage, openMonitoringSheet = true)

            // If user currently has the app open on ANY tab, slide up "I'm Monitoring" sheet live
            if (isAppInForeground) {
                val summary = "Temp: ${data.temperatureCelsius.toInt()}°C • Gas: ${data.gasLevelPpm} PPM • Time: ${data.activeMinutes} min"
                watchdogHandler.post {
                    foregroundAlertListener?.invoke("STOVE SAFETY ALERT", alertMessage, summary)
                }
            }

            // Log to in-app notifications collection
            StoveRepository.addNotification(
                message = alertMessage,
                dateLabel = "Today",
                timeLabel = timeStr,
                stoveId = stoveId
            )
        }
    }
}
