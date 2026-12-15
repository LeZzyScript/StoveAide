package com.example.stoveaide.views

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.ImageView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment
import com.example.stoveaide.R
import com.example.stoveaide.StoveNotificationHelper
import com.example.stoveaide.data.FirestoreManager
import com.example.stoveaide.data.StoveProfileManager
import com.example.stoveaide.data.StoveRepository
import com.example.stoveaide.databinding.ActivityMainBinding
import com.example.stoveaide.databinding.BottomSheetMonitoringAlertBinding
import com.example.stoveaide.fragments.DashboardFragment
import com.example.stoveaide.fragments.HistoryFragment
import com.example.stoveaide.fragments.ProfileFragment
import com.example.stoveaide.fragments.TipsFragment
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.firebase.firestore.SetOptions
import com.google.firebase.messaging.FirebaseMessaging

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var activeMonitoringSheet: BottomSheetDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.main) { _, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            binding.fragmentContainer.setPadding(0, systemBars.top, 0, 0)
            insets
        }

        // Create stove_alerts NotificationChannel (required for Android 8+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel("stove_alerts", "Stove Alerts", NotificationManager.IMPORTANCE_HIGH)
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }

        // Initialize local notification channel & request permission
        StoveNotificationHelper.initNotificationChannel(this)
        requestNotificationPermission()

        // Sync FCM token to current user profile in Firestore
        FirebaseMessaging.getInstance().token.addOnCompleteListener { task ->
            if (task.isSuccessful) {
                val token = task.result
                val uid = FirestoreManager.auth?.currentUser?.uid
                if (!token.isNullOrBlank() && !uid.isNullOrBlank()) {
                    FirestoreManager.realtimeDatabase?.getReference("users/$uid/fcmToken")
                        ?.setValue(token)
                    FirestoreManager.firestore?.collection("users")?.document(uid)
                        ?.set(mapOf("fcmToken" to token), SetOptions.merge())
                }
            }
        }
        val user = FirestoreManager.auth?.currentUser
        if (user != null) {
            FirestoreManager.getUserProfile(user.uid) { profile ->
                val stoveId = profile?.stoveDeviceId?.takeIf { it.isNotBlank() }
                    ?: StoveRepository.DEFAULT_STOVE_ID
                StoveNotificationHelper.startRealtimeSpikeMonitor(applicationContext, stoveId)
            }
        } else {
            StoveNotificationHelper.startRealtimeSpikeMonitor(
                applicationContext,
                StoveRepository.DEFAULT_STOVE_ID
            )
        }

        // Set default fragment
        loadFragment(DashboardFragment(), 0)

        // Setup bottom tab listeners
        binding.tabHome.setOnClickListener { loadFragment(DashboardFragment(), 0) }
        binding.tabHistory.setOnClickListener { loadFragment(HistoryFragment(), 1) }
        binding.tabTips.setOnClickListener { loadFragment(TipsFragment(), 2) }
        binding.tabProfile.setOnClickListener { loadFragment(ProfileFragment(), 3) }

        // If launched by tapping a safety warning notification, slide up "I'm Monitoring" sheet
        handleNotificationIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleNotificationIntent(intent)
    }

    private fun handleNotificationIntent(intent: Intent?) {
        if (intent == null) return
        val shouldOpenSheet = intent.getBooleanExtra(
            com.example.stoveaide.utils.StoveNotificationHelper.EXTRA_OPEN_MONITORING_SHEET,
            false
        )
        if (!shouldOpenSheet) return

        val alertTitle = intent.getStringExtra(
            com.example.stoveaide.utils.StoveNotificationHelper.EXTRA_ALERT_TITLE
        )?.ifBlank { null } ?: "STOVE SAFETY ALERT"
        val alertMessage = intent.getStringExtra(
            com.example.stoveaide.utils.StoveNotificationHelper.EXTRA_ALERT_MESSAGE
        )?.ifBlank { null } ?: "Please check your stove and tap I'm Monitoring if you are still actively cooking."

        // Clear extra so it does not re-open unexpectedly
        intent.removeExtra(com.example.stoveaide.utils.StoveNotificationHelper.EXTRA_OPEN_MONITORING_SHEET)

        // Ensure Dashboard is visible underneath and slide up the Monitoring BottomSheet
        loadFragment(DashboardFragment(), 0)
        val activeStove = StoveProfileManager.getActiveProfile(this)
        binding.root.post {
            showMonitoringBottomSheet(
                alertTag = alertTitle.uppercase(),
                alertMessage = alertMessage,
                telemetrySummary = "${activeStove.name} • ${activeStove.deviceId}",
                isDanger = true
            )
        }
    }

    fun showMonitoringBottomSheet(
        alertTag: String,
        alertMessage: String,
        telemetrySummary: String,
        isDanger: Boolean = true
    ) {
        if (isFinishing || isDestroyed) return
        if (activeMonitoringSheet?.isShowing == true) return

        val sheet = BottomSheetDialog(this)
        val sheetBinding = BottomSheetMonitoringAlertBinding.inflate(layoutInflater)
        sheet.setContentView(sheetBinding.root)

        sheetBinding.tvSheetAlertTag.text = alertTag
        sheetBinding.tvSheetAlertTag.setTextColor(
            ContextCompat.getColor(
                this,
                if (isDanger) R.color.status_dangerous_red else R.color.brand_terracotta
            )
        )
        sheetBinding.tvSheetMessage.text = alertMessage
        sheetBinding.tvSheetTelemetry.text = telemetrySummary

        // Show "Do not show cooking time alert again" ONLY for duration/time warnings (never mute heat/gas/flameout)
        val lowerTag = alertTag.lowercase()
        val lowerMsg = alertMessage.lowercase()
        val isDurationWarning = lowerTag.contains("longer") ||
            lowerMsg.contains("active for") ||
            lowerMsg.contains("been on") ||
            lowerMsg.contains("alert limit") ||
            lowerMsg.contains("limit:")
        sheetBinding.cbMuteDurationAlerts.visibility =
            if (isDurationWarning) android.view.View.VISIBLE else android.view.View.GONE
        sheetBinding.cbMuteDurationAlerts.isChecked = StoveNotificationHelper.isDurationAlertsMuted()

        sheetBinding.btnSheetConfirmMonitoring.setOnClickListener {
            val activeStove = StoveProfileManager.getActiveProfile(this)
            val muteDuration = isDurationWarning && sheetBinding.cbMuteDurationAlerts.isChecked
            if (muteDuration) {
                StoveNotificationHelper.setMuteDurationAlertsForSession(true)
            }
            FirestoreManager.checkInStove(activeStove.deviceId, currentMinutes = 0)
            StoveRepository.markLatestAlertsAsMonitored(activeStove.deviceId)
            val toastMsg = if (muteDuration) {
                "Confirmed monitored! Cooking time alerts muted for this session."
            } else {
                "Confirmed monitored! ${activeStove.name} timer reset."
            }
            Toast.makeText(this, toastMsg, Toast.LENGTH_SHORT).show()
            sheet.dismiss()
        }

        sheetBinding.btnSheetDismiss.setOnClickListener {
            sheet.dismiss()
        }

        sheet.setOnDismissListener {
            activeMonitoringSheet = null
        }

        activeMonitoringSheet = sheet
        sheet.show()
    }

    private fun requestNotificationPermission() {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
                android.content.pm.PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 101)
            }
        }
    }

    fun navigateToProfileTab() {
        loadFragment(ProfileFragment(), 3)
    }

    private fun loadFragment(fragment: Fragment, tabIndex: Int) {
        supportFragmentManager.beginTransaction()
            .replace(R.id.fragmentContainer, fragment)
            .commit()

        updateNavSelection(tabIndex)
    }

    private fun updateNavSelection(selectedIndex: Int) {
        val navItems = listOf(
            binding.ivNavHome to binding.tabHome,
            binding.ivNavHistory to binding.tabHistory,
            binding.ivNavTips to binding.tabTips,
            binding.ivNavProfile to binding.tabProfile
        )

        navItems.forEachIndexed { index, (imageView, frameLayout) ->
            if (index == selectedIndex) {
                frameLayout.setBackgroundResource(R.drawable.bg_nav_active_pill)
                imageView.setColorFilter(getColor(R.color.brand_terracotta))
            } else {
                frameLayout.background = null
                imageView.setColorFilter(getColor(R.color.text_muted))
            }
        }
    }

    override fun onResume() {
        super.onResume()
        StoveNotificationHelper.onAppForegrounded()
        StoveNotificationHelper.setForegroundAlertListener { title, message, summary ->
            showMonitoringBottomSheet(
                alertTag = title,
                alertMessage = message,
                telemetrySummary = summary,
                isDanger = true
            )
        }
    }

    override fun onPause() {
        super.onPause()
        StoveNotificationHelper.setForegroundAlertListener(null)
        StoveNotificationHelper.onAppBackgrounded()
    }
}
