package com.example.stoveaide.fragments

import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.method.HideReturnsTransformationMethod
import android.text.method.PasswordTransformationMethod
import android.view.inputmethod.EditorInfo
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.example.stoveaide.R
import com.example.stoveaide.data.FirestoreManager
import com.example.stoveaide.data.StoveProfileManager
import com.example.stoveaide.data.StoveRepository
import com.example.stoveaide.data.UsageLogger
import com.example.stoveaide.databinding.DialogAddStoveBinding
import com.example.stoveaide.databinding.DialogLiveActivityDetailBinding
import com.example.stoveaide.databinding.DialogManageWifiBinding
import com.example.stoveaide.databinding.FragmentDashboardBinding
import com.example.stoveaide.models.DiscoveredEsp32
import com.example.stoveaide.models.StoveData
import com.example.stoveaide.models.StoveProfile
import com.google.firebase.database.DataSnapshot
import com.google.firebase.database.DatabaseError
import com.google.firebase.database.ValueEventListener
import com.google.firebase.firestore.ListenerRegistration
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class DashboardFragment : Fragment() {

    private var _binding: FragmentDashboardBinding? = null
    private val binding get() = _binding!!
    private var stoveDataListener: ListenerRegistration? = null
    private var realtimeMinutesListener: ListenerRegistration? = null
    private var heartbeatListener: ListenerRegistration? = null

    private val offlineWatchdogHandler = Handler(Looper.getMainLooper())
    private var offlineWatchdogRunnable: Runnable? = null
    private var lastEsp32HeartbeatEpoch: Long = 0L
    private var lastStoveData: StoveData? = null
    private var isDeviceCurrentlyOnline: Boolean = true
    private var lastShownAlertSignature: String = ""
    private var activeAlertTag: String = ""
    private var activeAlertMessage: String = ""
    private var activeAlertIsDanger: Boolean = false

    private data class LiveSample(
        val timeShort: String,
        val timeFull: String,
        val tempC: Float,
        val gasPpm: Int,
        val flameDetected: Boolean
    )

    private val recentTempSamples = ArrayDeque<Float>()
    private val recentGasSamples = ArrayDeque<Float>()
    private val recentTimeLabels = ArrayDeque<String>()
    private val detailedSamples = ArrayDeque<LiveSample>()
    private var showGasTrend = false
    private var activeStoveProfile: StoveProfile = StoveProfile()

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentDashboardBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        // Set dynamic date
        val dateFormat = SimpleDateFormat("EEEE, MMMM d", Locale.ENGLISH)
        binding.tvDate.text = dateFormat.format(Date()).uppercase()

        // Top-right Profile Badge click listener -> navigates to Profile tab
        binding.tvProfileBadge.setOnClickListener {
            (activity as? com.example.stoveaide.views.MainActivity)?.navigateToProfileTab()
        }

        // Fetch User Profile seamlessly across Auth, Firestore, and LocalAuth
        loadUserProfile()

        // Initialize PulseFit-style Fire & Gas circle gauges + Live Activity area chart
        initSensorGraphs()

        // Render Multi-Stove Switcher and bind listeners to active stove profile
        activeStoveProfile = StoveProfileManager.getActiveProfile(requireContext())
        com.example.stoveaide.StoveNotificationHelper.setAlertThresholdMinutes(activeStoveProfile.alertThresholdMinutes)
        renderStoveProfileBar()
        bindActiveStoveListeners()

        binding.btnAlertPreference.setOnClickListener {
            showEditAlertPreferenceDialog()
        }

        binding.btnWifiPreference.setOnClickListener {
            showManageWifiDialog()
        }

        // Status banner tap -> re-open "I'm Monitoring" slider if an alert is active
        binding.alertBannerCard.setOnClickListener {
            if (isDeviceCurrentlyOnline && activeAlertTag.isNotBlank()) {
                val stove = lastStoveData
                val summary = if (stove != null) {
                    "Temp: ${stove.temperatureCelsius.toInt()}°C • Gas: ${stove.gasLevelPpm} PPM • Time: ${stove.activeMinutes} min"
                } else {
                    "${activeStoveProfile.name} • ${activeStoveProfile.deviceId}"
                }
                (activity as? com.example.stoveaide.views.MainActivity)?.showMonitoringBottomSheet(
                    alertTag = activeAlertTag,
                    alertMessage = activeAlertMessage,
                    telemetrySummary = summary,
                    isDanger = activeAlertIsDanger
                )
            }
        }

        binding.cardEsp32Control.setOnClickListener {
            val intent = android.content.Intent(requireContext(), com.example.stoveaide.views.LedControlActivity::class.java).apply {
                putExtra("extra_device_id", activeStoveProfile.deviceId)
                putExtra("extra_stove_name", activeStoveProfile.name)
            }
            startActivity(intent)
        }

        binding.tvTimerCount.setOnEditorActionListener { _, actionId, event ->
            val submitted = actionId == EditorInfo.IME_ACTION_DONE ||
                (event?.keyCode == android.view.KeyEvent.KEYCODE_ENTER)
            if (submitted) {
                syncTimerInput()
            }
            submitted
        }

        binding.tvTimerCount.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) {
                syncTimerInput()
            }
        }
    }

    private fun initSensorGraphs() {
        val ctx = context ?: return
        binding.fireGaugeView.accentColor = ContextCompat.getColor(ctx, R.color.brand_terracotta)
        binding.fireGaugeView.primaryValueText = "0°C"
        binding.fireGaugeView.secondaryUnitText = "Standby"
        binding.fireGaugeView.progress = 0f

        binding.gasGaugeView.accentColor = ContextCompat.getColor(ctx, R.color.brand_teal)
        binding.gasGaugeView.primaryValueText = "0"
        binding.gasGaugeView.secondaryUnitText = "PPM"
        binding.gasGaugeView.progress = 0f

        binding.liveTrendChart.lineColor = ContextCompat.getColor(ctx, R.color.brand_terracotta)
        binding.liveTrendChart.setChartData(
            values = listOf(0f, 0f, 0f, 0f, 0f),
            labels = listOf("--", "--", "--", "--", "Now"),
            suggestedMaxY = 250f
        )

        binding.btnToggleTrendMode.setOnClickListener {
            showGasTrend = !showGasTrend
            refreshTrendChart()
        }

        binding.cardLiveTrend.setOnClickListener {
            showLiveActivityDetailDialog()
        }
    }

    private fun showLiveActivityDetailDialog() {
        val ctx = context ?: return
        val detailBinding = DialogLiveActivityDetailBinding.inflate(layoutInflater)
        detailBinding.tvDetailActivitySub.text =
            "${activeStoveProfile.name} • ${activeStoveProfile.deviceId}"

        val dialog = AlertDialog.Builder(ctx)
            .setView(detailBinding.root)
            .create()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)

        var detailGasMode = showGasTrend

        fun renderDetail() {
            val samples = detailedSamples.toList()
            val values = if (detailGasMode) {
                samples.map { it.gasPpm.toFloat() }
            } else {
                samples.map { it.tempC }
            }
            val labels = if (samples.isEmpty()) {
                listOf("--", "Now")
            } else if (samples.size <= 4) {
                samples.map { it.timeShort }
            } else {
                listOf(
                    samples.first().timeShort,
                    samples[samples.size / 3].timeShort,
                    samples[(samples.size * 2) / 3].timeShort,
                    samples.last().timeShort
                )
            }

            val unit = if (detailGasMode) " PPM" else "°C"
            val currentVal = values.lastOrNull() ?: 0f
            val peakVal = values.maxOrNull() ?: 0f
            val avgVal = if (values.isNotEmpty()) values.average().toFloat() else 0f

            detailBinding.tvStatCurrent.text = "${currentVal.toInt()}$unit"
            detailBinding.tvStatPeak.text = "${peakVal.toInt()}$unit"
            detailBinding.tvStatAverage.text = "${avgVal.toInt()}$unit"

            if (detailGasMode) {
                detailBinding.btnDetailToggleMode.text = "Gas PPM"
                detailBinding.btnDetailToggleMode.setTextColor(ContextCompat.getColor(ctx, R.color.brand_teal))
                detailBinding.detailAreaChart.lineColor = ContextCompat.getColor(ctx, R.color.brand_teal)
                detailBinding.detailAreaChart.setChartData(
                    if (values.size >= 2) values else listOf(0f, currentVal),
                    labels,
                    suggestedMaxY = 450f
                )
            } else {
                detailBinding.btnDetailToggleMode.text = "Temp °C"
                detailBinding.btnDetailToggleMode.setTextColor(ContextCompat.getColor(ctx, R.color.brand_terracotta))
                detailBinding.detailAreaChart.lineColor = ContextCompat.getColor(ctx, R.color.brand_terracotta)
                detailBinding.detailAreaChart.setChartData(
                    if (values.size >= 2) values else listOf(0f, currentVal),
                    labels,
                    suggestedMaxY = 250f
                )
            }

            // Populate compact portrait rows (newest first, up to 8 rows)
            detailBinding.containerRecentReadings.removeAllViews()
            val density = resources.displayMetrics.density
            val padH = (10 * density).toInt()
            val padV = (7 * density).toInt()
            val marginB = (5 * density).toInt()

            if (samples.isEmpty()) {
                val tv = TextView(ctx).apply {
                    text = "Waiting for live sensor updates from ${activeStoveProfile.deviceId}..."
                    textSize = 12f
                    setTextColor(ContextCompat.getColor(ctx, R.color.text_muted))
                }
                detailBinding.containerRecentReadings.addView(tv)
            } else {
                samples.asReversed().take(8).forEach { s ->
                    val row = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        setPadding(padH, padV, padH, padV)
                        setBackgroundResource(R.drawable.bg_input_outlined)
                        gravity = android.view.Gravity.CENTER_VERTICAL
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { setMargins(0, 0, 0, marginB) }

                        val timeTv = TextView(ctx).apply {
                            text = s.timeFull
                            textSize = 11.5f
                            setTextColor(ContextCompat.getColor(ctx, R.color.text_muted))
                            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.1f)
                        }
                        val tempTv = TextView(ctx).apply {
                            text = "${s.tempC.toInt()}°C"
                            textSize = 12f
                            setTextColor(ContextCompat.getColor(ctx, R.color.brand_terracotta))
                            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.8f)
                        }
                        val gasTv = TextView(ctx).apply {
                            text = "${s.gasPpm} PPM"
                            textSize = 12f
                            setTextColor(ContextCompat.getColor(ctx, R.color.brand_teal))
                            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.0f)
                        }
                        val flameTv = TextView(ctx).apply {
                            text = if (s.flameDetected) "Flame ON" else "Standby"
                            textSize = 11.5f
                            setTextColor(
                                ContextCompat.getColor(
                                    ctx,
                                    if (s.flameDetected) R.color.accent_orange else R.color.text_muted
                                )
                            )
                        }
                        addView(timeTv)
                        addView(tempTv)
                        addView(gasTv)
                        addView(flameTv)
                    }
                    detailBinding.containerRecentReadings.addView(row)
                }
            }
        }

        detailBinding.btnDetailToggleMode.setOnClickListener {
            detailGasMode = !detailGasMode
            renderDetail()
        }

        detailBinding.btnCloseActivityDetail.setOnClickListener {
            dialog.dismiss()
        }

        renderDetail()
        dialog.show()
    }

    private fun updateFireAndGasGauges(flameDetected: Boolean, tempC: Float, gasPpm: Int) {
        val ctx = context ?: return

        // Fire / Heat circle gauge (0..300°C scale; if flame is on with 0°C fallback, show 45%)
        val fireProgress = when {
            tempC > 0f -> (tempC / 300f) * 100f
            flameDetected -> 45f
            else -> 0f
        }
        binding.fireGaugeView.progress = fireProgress
        binding.fireGaugeView.primaryValueText = if (tempC > 0f) "${tempC.toInt()}°C" else if (flameDetected) "ON" else "OFF"
        binding.fireGaugeView.secondaryUnitText = when {
            tempC >= 250f -> "High Spike"
            flameDetected -> "Flame On"
            tempC > 40f -> "Cooling"
            else -> "Stove Off"
        }
        binding.fireGaugeView.accentColor = ContextCompat.getColor(
            ctx,
            when {
                tempC >= 250f -> R.color.status_dangerous_red
                flameDetected || tempC >= 120f -> R.color.accent_orange
                else -> R.color.brand_terracotta
            }
        )

        // Gas (LPG) circle gauge (0..500 PPM scale)
        binding.gasGaugeView.progress = (gasPpm / 500f) * 100f
        binding.gasGaugeView.primaryValueText = gasPpm.toString()
        binding.gasGaugeView.secondaryUnitText = when {
            gasPpm >= 400 -> "PPM • Leak"
            gasPpm > 150 -> "PPM • Normal"
            else -> "PPM • Safe"
        }
        binding.gasGaugeView.accentColor = ContextCompat.getColor(
            ctx,
            when {
                gasPpm >= 400 -> R.color.status_dangerous_red
                gasPpm > 150 -> R.color.brand_terracotta
                else -> R.color.brand_teal
            }
        )
    }

    private fun appendTrendSample(tempC: Float, gasPpm: Float, flameDetected: Boolean = false) {
        val maxSamples = 8
        val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())
        val fullTimeFmt = SimpleDateFormat("h:mm:ss a", Locale.getDefault())
        val nowDate = Date()
        val shortTime = timeFmt.format(nowDate)
        val fullTime = fullTimeFmt.format(nowDate)

        if (recentTempSamples.size >= maxSamples) {
            recentTempSamples.removeFirst()
            recentGasSamples.removeFirst()
            recentTimeLabels.removeFirst()
        }
        recentTempSamples.addLast(tempC)
        recentGasSamples.addLast(gasPpm)
        recentTimeLabels.addLast(shortTime)

        if (detailedSamples.size >= 15) {
            detailedSamples.removeFirst()
        }
        detailedSamples.addLast(
            LiveSample(
                timeShort = shortTime,
                timeFull = fullTime,
                tempC = tempC,
                gasPpm = gasPpm.toInt(),
                flameDetected = flameDetected
            )
        )
        refreshTrendChart()
    }

    private fun refreshTrendChart() {
        val ctx = context ?: return
        if (showGasTrend) {
            binding.btnToggleTrendMode.text = "Gas PPM"
            binding.btnToggleTrendMode.setTextColor(ContextCompat.getColor(ctx, R.color.brand_teal))
            binding.liveTrendChart.lineColor = ContextCompat.getColor(ctx, R.color.brand_teal)
            val data = if (recentGasSamples.size >= 2) recentGasSamples.toList() else listOf(0f, recentGasSamples.lastOrNull() ?: 0f)
            val labels = buildAxisLabels()
            binding.liveTrendChart.setChartData(data, labels, suggestedMaxY = 450f)
        } else {
            binding.btnToggleTrendMode.text = "Temp °C"
            binding.btnToggleTrendMode.setTextColor(ContextCompat.getColor(ctx, R.color.brand_terracotta))
            binding.liveTrendChart.lineColor = ContextCompat.getColor(ctx, R.color.brand_terracotta)
            val data = if (recentTempSamples.size >= 2) recentTempSamples.toList() else listOf(0f, recentTempSamples.lastOrNull() ?: 0f)
            val labels = buildAxisLabels()
            binding.liveTrendChart.setChartData(data, labels, suggestedMaxY = 250f)
        }
    }

    private fun buildAxisLabels(): List<String> {
        if (recentTimeLabels.isEmpty()) return listOf("--", "--", "--", "--", "Now")
        val list = recentTimeLabels.toList()
        return if (list.size <= 5) list else listOf(
            list.first(),
            list[list.size / 3],
            list[(list.size * 2) / 3],
            list.last()
        )
    }

    private fun syncTimerInput() {
        val minutes = binding.tvTimerCount.text.toString().trim().toIntOrNull()
        if (minutes == null || minutes < 0) {
            Toast.makeText(context, "Please enter a valid number of minutes.", Toast.LENGTH_SHORT).show()
            return
        }

        binding.tvTimerLabel.text = "Syncing..."
        FirestoreManager.updateRealtimeMinutes(minutes, activeStoveProfile.deviceId) { success ->
            if (_binding == null) return@updateRealtimeMinutes
            if (success) {
                binding.tvTimerLabel.text = "Cooking duration"
                Toast.makeText(context, "Timer set to $minutes min.", Toast.LENGTH_SHORT).show()
            } else {
                binding.tvTimerLabel.text = "Sync failed"
                Toast.makeText(context, "Failed to update timer.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun renderStoveProfileBar() {
        val ctx = context ?: return
        val profiles = StoveProfileManager.getProfiles(ctx)
        activeStoveProfile = StoveProfileManager.getActiveProfile(ctx)

        binding.tvSectionTitle.text = "${activeStoveProfile.name} • ${activeStoveProfile.deviceId}"
        binding.btnAlertPreference.text =
            "Alert: ${StoveProfileManager.formatDurationLabel(activeStoveProfile.alertThresholdMinutes)}"
        binding.layoutStoveProfileChips.removeAllViews()

        val density = resources.displayMetrics.density
        val padH = (14 * density).toInt()
        val padV = (7 * density).toInt()
        val marginEnd = (8 * density).toInt()

        profiles.forEach { profile ->
            val isSelected = profile.id == activeStoveProfile.id
            val chip = TextView(ctx).apply {
                text = profile.name
                textSize = 12.5f
                setPadding(padH, padV, padH, padV)
                setBackgroundResource(if (isSelected) R.drawable.bg_pill_black else R.drawable.bg_pill_white)
                setTextColor(
                    ContextCompat.getColor(
                        ctx,
                        if (isSelected) R.color.white else R.color.text_primary
                    )
                )
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, 0, marginEnd, 0) }

                setOnClickListener {
                    if (profile.id != activeStoveProfile.id) {
                        activeStoveProfile = StoveProfileManager.setActiveProfile(ctx, profile.id)
                        com.example.stoveaide.StoveNotificationHelper.setAlertThresholdMinutes(
                            activeStoveProfile.alertThresholdMinutes
                        )
                        renderStoveProfileBar()
                        bindActiveStoveListeners()
                    }
                }

                setOnLongClickListener {
                    if (profiles.size > 1) {
                        AlertDialog.Builder(ctx)
                            .setTitle("Remove Stove Profile")
                            .setMessage("Remove \"${profile.name}\" (${profile.deviceId}) from your stove list?")
                            .setPositiveButton("Remove") { _, _ ->
                                StoveProfileManager.removeProfile(ctx, profile.id)
                                activeStoveProfile = StoveProfileManager.getActiveProfile(ctx)
                                renderStoveProfileBar()
                                bindActiveStoveListeners()
                            }
                            .setNegativeButton("Cancel", null)
                            .show()
                    }
                    true
                }
            }
            binding.layoutStoveProfileChips.addView(chip)
        }

        // "+ Add Stove" pill button
        val addChip = TextView(ctx).apply {
            text = "+ Add Stove"
            textSize = 12.5f
            setPadding(padH, padV, padH, padV)
            setBackgroundResource(R.drawable.bg_pill_white)
            setTextColor(ContextCompat.getColor(ctx, R.color.brand_terracotta))
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { showAddStoveDialog() }
        }
        binding.layoutStoveProfileChips.addView(addChip)
    }

    private fun showAddStoveDialog() {
        val ctx = context ?: return
        val dialogBinding = DialogAddStoveBinding.inflate(layoutInflater)
        val dialog = AlertDialog.Builder(ctx)
            .setView(dialogBinding.root)
            .create()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)

        var selectedDeviceId: String? = null
        var discoveredDevices: List<DiscoveredEsp32> = emptyList()
        var selectedAlertMinutes: Int? = null
        var isCustomTimeMode = false
        var isCustomUnitHours = false
        var isAddNewWifiMode = false

        fun updateWifiModeChips() {
            dialogBinding.chipWifiKeep.setBackgroundResource(
                if (!isAddNewWifiMode) R.drawable.bg_pill_black else R.drawable.bg_pill_white
            )
            dialogBinding.chipWifiKeep.setTextColor(
                ContextCompat.getColor(ctx, if (!isAddNewWifiMode) R.color.white else R.color.text_secondary)
            )
            dialogBinding.chipWifiAddNew.setBackgroundResource(
                if (isAddNewWifiMode) R.drawable.bg_pill_black else R.drawable.bg_pill_white
            )
            dialogBinding.chipWifiAddNew.setTextColor(
                ContextCompat.getColor(ctx, if (isAddNewWifiMode) R.color.white else R.color.brand_teal)
            )
            dialogBinding.layoutWifiInputs.visibility = if (isAddNewWifiMode) View.VISIBLE else View.GONE
        }

        dialogBinding.chipWifiKeep.setOnClickListener {
            isAddNewWifiMode = false
            dialogBinding.tvAddWifiError.visibility = View.GONE
            dialogBinding.etAddWifiSsid.setBackgroundResource(R.drawable.bg_input_outlined)
            updateWifiModeChips()
        }

        dialogBinding.chipWifiAddNew.setOnClickListener {
            isAddNewWifiMode = true
            dialogBinding.tvAddWifiError.visibility = View.GONE
            updateWifiModeChips()
            dialogBinding.etAddWifiSsid.requestFocus()
        }

        dialogBinding.btnOpenSetupPortal.setOnClickListener {
            openCaptivePortalBrowser()
        }

        dialogBinding.cbShowAddWifiPassword.setOnCheckedChangeListener { _, isChecked ->
            togglePasswordVisibility(dialogBinding.etAddWifiPassword, isChecked)
        }

        updateWifiModeChips()

        dialogBinding.btnCustomTimeUnit.text = "mins ▾"
        dialogBinding.btnCustomTimeUnit.setOnClickListener {
            isCustomUnitHours = !isCustomUnitHours
            dialogBinding.btnCustomTimeUnit.text = if (isCustomUnitHours) "hrs ▾" else "mins ▾"
            dialogBinding.tvAlertTimeError.visibility = View.GONE
            dialogBinding.etCustomAlertMinutes.setBackgroundResource(R.drawable.bg_input_outlined)
        }

        val presetChips = listOf(
            dialogBinding.chipTime30m to 30,
            dialogBinding.chipTime1h to 60,
            dialogBinding.chipTime2h to 120,
            dialogBinding.chipTime3h to 180,
            dialogBinding.chipTime5h to 300
        )

        fun updateAlertChipStyles() {
            presetChips.forEach { (chip, mins) ->
                val selected = !isCustomTimeMode && selectedAlertMinutes == mins
                chip.setBackgroundResource(if (selected) R.drawable.bg_pill_black else R.drawable.bg_pill_white)
                chip.setTextColor(
                    ContextCompat.getColor(
                        ctx,
                        if (selected) R.color.white else R.color.text_secondary
                    )
                )
            }
            dialogBinding.chipTimeCustom.setBackgroundResource(
                if (isCustomTimeMode) R.drawable.bg_pill_black else R.drawable.bg_pill_white
            )
            dialogBinding.chipTimeCustom.setTextColor(
                ContextCompat.getColor(
                    ctx,
                    if (isCustomTimeMode) R.color.white else R.color.brand_terracotta
                )
            )
            dialogBinding.layoutCustomMinutes.visibility = if (isCustomTimeMode) View.VISIBLE else View.GONE
        }

        presetChips.forEach { (chip, mins) ->
            chip.setOnClickListener {
                isCustomTimeMode = false
                selectedAlertMinutes = mins
                dialogBinding.tvAlertTimeError.visibility = View.GONE
                dialogBinding.etCustomAlertMinutes.setBackgroundResource(R.drawable.bg_input_outlined)
                updateAlertChipStyles()
            }
        }

        dialogBinding.chipTimeCustom.setOnClickListener {
            isCustomTimeMode = true
            selectedAlertMinutes = null
            dialogBinding.tvAlertTimeError.visibility = View.GONE
            updateAlertChipStyles()
            dialogBinding.etCustomAlertMinutes.requestFocus()
        }

        updateAlertChipStyles()

        fun renderDeviceList() {
            dialogBinding.containerDetectedDevices.removeAllViews()
            val density = resources.displayMetrics.density
            val pad = (12 * density).toInt()
            val marginB = (8 * density).toInt()

            if (discoveredDevices.isEmpty()) {
                dialogBinding.tvScanStatus.text = "No StoveAide ESP32 found in Firebase yet. Power on your ESP32 and tap Rescan."
                return
            }

            val onlineCount = discoveredDevices.count { it.isOnline }
            dialogBinding.tvScanStatus.text = if (onlineCount > 0) {
                "$onlineCount active StoveAide ESP32 online (tap to select):"
            } else {
                "${discoveredDevices.size} StoveAide ESP32 detected in Firebase (tap to select):"
            }

            discoveredDevices.forEach { dev ->
                val isSelected = selectedDeviceId == dev.deviceId
                val card = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(pad, pad, pad, pad)
                    setBackgroundResource(
                        if (isSelected) R.drawable.bg_input_outlined_error else R.drawable.bg_input_outlined
                    )
                    isClickable = true
                    isFocusable = true
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { setMargins(0, 0, 0, marginB) }

                    val title = TextView(ctx).apply {
                        text = "${dev.deviceId}  •  ${if (dev.isOnline) "ACTIVE" else "STANDBY"}"
                        textSize = 13.5f
                        setTextColor(
                            ContextCompat.getColor(
                                ctx,
                                if (dev.isOnline) R.color.status_online_text else R.color.text_primary
                            )
                        )
                    }
                    val sub = TextView(ctx).apply {
                        val ipPart = if (dev.ipAddress.isNotBlank()) "IP ${dev.ipAddress}" else "Firebase RTDB"
                        text = "${dev.product} ESP32 • $ipPart"
                        textSize = 11.5f
                        setTextColor(ContextCompat.getColor(ctx, R.color.text_muted))
                    }
                    addView(title)
                    addView(sub)

                    setOnClickListener {
                        selectedDeviceId = dev.deviceId
                        renderDeviceList()
                    }
                }
                dialogBinding.containerDetectedDevices.addView(card)
            }
        }

        fun runScan() {
            dialogBinding.tvScanStatus.text = "Scanning Firebase for active StoveAide ESP32 devices..."
            dialogBinding.containerDetectedDevices.removeAllViews()
            StoveProfileManager.discoverActiveStoveAideDevices(
                onResult = { devices ->
                    discoveredDevices = devices
                    if (selectedDeviceId == null && devices.isNotEmpty()) {
                        selectedDeviceId = devices.first().deviceId
                    }
                    renderDeviceList()
                },
                onError = { err ->
                    dialogBinding.tvScanStatus.text = "Scan error: $err"
                }
            )
        }

        dialogBinding.btnRescanEsp32.setOnClickListener { runScan() }
        dialogBinding.btnCancelAddStove.setOnClickListener { dialog.dismiss() }

        dialogBinding.btnConfirmAddStove.setOnClickListener {
            dialogBinding.etStoveProfileName.setBackgroundResource(R.drawable.bg_input_outlined)
            dialogBinding.tvStoveNameError.visibility = View.GONE
            dialogBinding.etCustomAlertMinutes.setBackgroundResource(R.drawable.bg_input_outlined)
            dialogBinding.tvAlertTimeError.visibility = View.GONE
            dialogBinding.etAddWifiSsid.setBackgroundResource(R.drawable.bg_input_outlined)
            dialogBinding.tvAddWifiError.visibility = View.GONE

            val profileName = dialogBinding.etStoveProfileName.text.toString().trim()
            var valid = true

            if (profileName.isEmpty()) {
                dialogBinding.etStoveProfileName.setBackgroundResource(R.drawable.bg_input_outlined_error)
                dialogBinding.tvStoveNameError.text = "Please enter a name for this stove profile."
                dialogBinding.tvStoveNameError.visibility = View.VISIBLE
                valid = false
            }

            val chosenId = selectedDeviceId
            if (chosenId.isNullOrBlank()) {
                dialogBinding.tvStoveNameError.text = "No StoveAide ESP32 selected. Tap Rescan to detect an active device."
                dialogBinding.tvStoveNameError.visibility = View.VISIBLE
                valid = false
            }

            val finalAlertMinutes: Int? = if (isCustomTimeMode) {
                val raw = dialogBinding.etCustomAlertMinutes.text.toString().trim()
                val parsed = raw.toIntOrNull()
                if (raw.isEmpty() || parsed == null || parsed < 1) {
                    dialogBinding.etCustomAlertMinutes.setBackgroundResource(R.drawable.bg_input_outlined_error)
                    val unitLabel = if (isCustomUnitHours) "hours" else "minutes"
                    dialogBinding.tvAlertTimeError.text = "Please enter a valid alert time in $unitLabel (at least 1)."
                    dialogBinding.tvAlertTimeError.visibility = View.VISIBLE
                    valid = false
                    null
                } else {
                    if (isCustomUnitHours) parsed * 60 else parsed
                }
            } else {
                if (selectedAlertMinutes == null) {
                    dialogBinding.tvAlertTimeError.text = "Please select a notification interval or choose Custom."
                    dialogBinding.tvAlertTimeError.visibility = View.VISIBLE
                    valid = false
                    null
                } else {
                    selectedAlertMinutes
                }
            }

            val newWifiSsid = dialogBinding.etAddWifiSsid.text.toString().trim()
            val newWifiPass = dialogBinding.etAddWifiPassword.text.toString()
            if (isAddNewWifiMode && newWifiSsid.isEmpty()) {
                dialogBinding.etAddWifiSsid.setBackgroundResource(R.drawable.bg_input_outlined_error)
                dialogBinding.tvAddWifiError.text = "Please enter the Wi-Fi or hotspot name (SSID)."
                dialogBinding.tvAddWifiError.visibility = View.VISIBLE
                valid = false
            }

            if (!valid || chosenId.isNullOrBlank() || finalAlertMinutes == null) return@setOnClickListener

            if (isAddNewWifiMode && newWifiSsid.isNotEmpty()) {
                StoveProfileManager.addDeviceWifiNetwork(chosenId, newWifiSsid, newWifiPass)
            }

            activeStoveProfile = StoveProfileManager.addProfile(ctx, profileName, chosenId, finalAlertMinutes)
            com.example.stoveaide.StoveNotificationHelper.setAlertThresholdMinutes(finalAlertMinutes)
            dialog.dismiss()
            renderStoveProfileBar()
            bindActiveStoveListeners()
        }

        dialog.show()
        runScan()
    }

    private fun openCaptivePortalBrowser() {
        val ctx = context ?: return
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("http://192.168.4.1")))
        } catch (_: Exception) {
            Toast.makeText(ctx, "Connect phone to 'StoveAide-Setup' Wi-Fi, then open http://192.168.4.1", Toast.LENGTH_LONG).show()
        }
    }

    private fun showManageWifiDialog() {
        val ctx = context ?: return
        val dialogBinding = DialogManageWifiBinding.inflate(layoutInflater)
        val deviceId = activeStoveProfile.deviceId
        dialogBinding.tvWifiDialogTitle.text = "Wi-Fi for ${activeStoveProfile.name}"

        val dialog = AlertDialog.Builder(ctx)
            .setView(dialogBinding.root)
            .create()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)

        fun refreshWifiList() {
            dialogBinding.tvWifiDialogStatus.text = "Checking $deviceId Wi-Fi status..."
            dialogBinding.containerSavedWifi.removeAllViews()
            StoveProfileManager.fetchDeviceWifiState(
                deviceId = deviceId,
                onResult = { state ->
                    val statusLine = when {
                        state.isOnline && state.connectedSsid.isNotBlank() ->
                            "Connected: ${state.connectedSsid} (${state.ipAddress})"
                        state.isOnline ->
                            "Online • IP ${state.ipAddress}"
                        state.connectedSsid.isNotBlank() ->
                            "Last Wi-Fi: ${state.connectedSsid} (Standby)"
                        else ->
                            "$deviceId • Waiting for ESP32 heartbeat"
                    }
                    dialogBinding.tvWifiDialogStatus.text = statusLine

                    val density = resources.displayMetrics.density
                    val padH = (12 * density).toInt()
                    val padV = (8 * density).toInt()
                    val marginB = (6 * density).toInt()

                    if (state.savedNetworks.isEmpty()) {
                        val emptyTv = TextView(ctx).apply {
                            text = "No extra fallback networks added in app yet. Default ESP32 Wi-Fi is active."
                            textSize = 12f
                            setTextColor(ContextCompat.getColor(ctx, R.color.text_muted))
                        }
                        dialogBinding.containerSavedWifi.addView(emptyTv)
                    } else {
                        state.savedNetworks.forEach { net ->
                            val row = LinearLayout(ctx).apply {
                                orientation = LinearLayout.HORIZONTAL
                                setPadding(padH, padV, padH, padV)
                                setBackgroundResource(R.drawable.bg_input_outlined)
                                gravity = android.view.Gravity.CENTER_VERTICAL
                                layoutParams = LinearLayout.LayoutParams(
                                    LinearLayout.LayoutParams.MATCH_PARENT,
                                    LinearLayout.LayoutParams.WRAP_CONTENT
                                ).apply { setMargins(0, 0, 0, marginB) }

                                val ssidTv = TextView(ctx).apply {
                                    val activeTag = if (net.ssid.equals(state.connectedSsid, ignoreCase = true) && state.isOnline) " • Active" else ""
                                    text = "${net.ssid}$activeTag"
                                    textSize = 13f
                                    setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
                                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                                }
                                val removeBtn = TextView(ctx).apply {
                                    text = "Remove"
                                    textSize = 12f
                                    setTextColor(ContextCompat.getColor(ctx, R.color.input_error_red))
                                    isClickable = true
                                    isFocusable = true
                                    setPadding((8 * density).toInt(), 0, 0, 0)
                                    setOnClickListener {
                                        StoveProfileManager.removeDeviceWifiNetwork(deviceId, net.id) {
                                            refreshWifiList()
                                        }
                                    }
                                }
                                addView(ssidTv)
                                addView(removeBtn)
                            }
                            dialogBinding.containerSavedWifi.addView(row)
                        }
                    }
                },
                onError = { err ->
                    dialogBinding.tvWifiDialogStatus.text = "Unable to load Wi-Fi state: $err"
                }
            )
        }

        dialogBinding.btnOpenPortalFromManage.setOnClickListener {
            openCaptivePortalBrowser()
        }

        dialogBinding.cbShowManageWifiPassword.setOnCheckedChangeListener { _, isChecked ->
            togglePasswordVisibility(dialogBinding.etManageWifiPassword, isChecked)
        }

        dialogBinding.btnCloseManageWifi.setOnClickListener { dialog.dismiss() }

        dialogBinding.btnSaveNewWifi.setOnClickListener {
            dialogBinding.etManageWifiSsid.setBackgroundResource(R.drawable.bg_input_outlined)
            dialogBinding.tvManageWifiSsidError.visibility = View.GONE

            val ssid = dialogBinding.etManageWifiSsid.text.toString().trim()
            val pass = dialogBinding.etManageWifiPassword.text.toString()

            if (ssid.isEmpty()) {
                dialogBinding.etManageWifiSsid.setBackgroundResource(R.drawable.bg_input_outlined_error)
                dialogBinding.tvManageWifiSsidError.text = "Please enter a Wi-Fi or hotspot name (SSID)."
                dialogBinding.tvManageWifiSsidError.visibility = View.VISIBLE
                return@setOnClickListener
            }

            StoveProfileManager.addDeviceWifiNetwork(deviceId, ssid, pass) { ok, err ->
                if (ok) {
                    dialogBinding.etManageWifiSsid.setText("")
                    dialogBinding.etManageWifiPassword.setText("")
                    refreshWifiList()
                } else {
                    dialogBinding.tvManageWifiSsidError.text = err ?: "Failed to save Wi-Fi network."
                    dialogBinding.tvManageWifiSsidError.visibility = View.VISIBLE
                }
            }
        }

        dialog.show()
        refreshWifiList()
    }

    private fun showEditAlertPreferenceDialog() {
        val ctx = context ?: return
        val dialogBinding = DialogAddStoveBinding.inflate(layoutInflater)
        dialogBinding.tvDialogTitle.text = "Alert Time for ${activeStoveProfile.name}"
        dialogBinding.tvDialogSubtitle.text =
            "Choose when StoveAide notifies your phone if ${activeStoveProfile.name} (${activeStoveProfile.deviceId}) stays on."
        dialogBinding.layoutDeviceSection.visibility = View.GONE
        dialogBinding.layoutProfileNameSection.visibility = View.GONE
        dialogBinding.layoutWifiSetupSection.visibility = View.GONE
        dialogBinding.btnConfirmAddStove.text = "Save Time"

        val dialog = AlertDialog.Builder(ctx)
            .setView(dialogBinding.root)
            .create()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)

        val presetValues = setOf(30, 60, 120, 180, 300)
        val currentMins = activeStoveProfile.alertThresholdMinutes
        var isCustomTimeMode = currentMins !in presetValues
        var isCustomUnitHours = isCustomTimeMode && currentMins >= 60 && currentMins % 60 == 0
        var selectedAlertMinutes: Int? = if (!isCustomTimeMode) currentMins else null

        if (isCustomTimeMode) {
            val displayVal = if (isCustomUnitHours) currentMins / 60 else currentMins
            dialogBinding.etCustomAlertMinutes.setText(displayVal.toString())
        }
        dialogBinding.btnCustomTimeUnit.text = if (isCustomUnitHours) "hrs ▾" else "mins ▾"
        dialogBinding.btnCustomTimeUnit.setOnClickListener {
            isCustomUnitHours = !isCustomUnitHours
            dialogBinding.btnCustomTimeUnit.text = if (isCustomUnitHours) "hrs ▾" else "mins ▾"
            dialogBinding.tvAlertTimeError.visibility = View.GONE
            dialogBinding.etCustomAlertMinutes.setBackgroundResource(R.drawable.bg_input_outlined)
        }

        val presetChips = listOf(
            dialogBinding.chipTime30m to 30,
            dialogBinding.chipTime1h to 60,
            dialogBinding.chipTime2h to 120,
            dialogBinding.chipTime3h to 180,
            dialogBinding.chipTime5h to 300
        )

        fun updateAlertChipStyles() {
            presetChips.forEach { (chip, mins) ->
                val selected = !isCustomTimeMode && selectedAlertMinutes == mins
                chip.setBackgroundResource(if (selected) R.drawable.bg_pill_black else R.drawable.bg_pill_white)
                chip.setTextColor(
                    ContextCompat.getColor(
                        ctx,
                        if (selected) R.color.white else R.color.text_secondary
                    )
                )
            }
            dialogBinding.chipTimeCustom.setBackgroundResource(
                if (isCustomTimeMode) R.drawable.bg_pill_black else R.drawable.bg_pill_white
            )
            dialogBinding.chipTimeCustom.setTextColor(
                ContextCompat.getColor(
                    ctx,
                    if (isCustomTimeMode) R.color.white else R.color.brand_terracotta
                )
            )
            dialogBinding.layoutCustomMinutes.visibility = if (isCustomTimeMode) View.VISIBLE else View.GONE
        }

        presetChips.forEach { (chip, mins) ->
            chip.setOnClickListener {
                isCustomTimeMode = false
                selectedAlertMinutes = mins
                dialogBinding.tvAlertTimeError.visibility = View.GONE
                dialogBinding.etCustomAlertMinutes.setBackgroundResource(R.drawable.bg_input_outlined)
                updateAlertChipStyles()
            }
        }

        dialogBinding.chipTimeCustom.setOnClickListener {
            isCustomTimeMode = true
            selectedAlertMinutes = null
            dialogBinding.tvAlertTimeError.visibility = View.GONE
            updateAlertChipStyles()
            dialogBinding.etCustomAlertMinutes.requestFocus()
        }

        updateAlertChipStyles()

        dialogBinding.btnCancelAddStove.setOnClickListener { dialog.dismiss() }
        dialogBinding.btnConfirmAddStove.setOnClickListener {
            dialogBinding.etCustomAlertMinutes.setBackgroundResource(R.drawable.bg_input_outlined)
            dialogBinding.tvAlertTimeError.visibility = View.GONE

            val finalMinutes: Int? = if (isCustomTimeMode) {
                val raw = dialogBinding.etCustomAlertMinutes.text.toString().trim()
                val parsed = raw.toIntOrNull()
                if (raw.isEmpty() || parsed == null || parsed < 1) {
                    dialogBinding.etCustomAlertMinutes.setBackgroundResource(R.drawable.bg_input_outlined_error)
                    val unitLabel = if (isCustomUnitHours) "hours" else "minutes"
                    dialogBinding.tvAlertTimeError.text = "Please enter a valid alert time in $unitLabel (at least 1)."
                    dialogBinding.tvAlertTimeError.visibility = View.VISIBLE
                    null
                } else {
                    if (isCustomUnitHours) parsed * 60 else parsed
                }
            } else {
                if (selectedAlertMinutes == null) {
                    dialogBinding.tvAlertTimeError.text = "Please select a notification interval or choose Custom."
                    dialogBinding.tvAlertTimeError.visibility = View.VISIBLE
                    null
                } else selectedAlertMinutes
            }

            if (finalMinutes == null) return@setOnClickListener

            activeStoveProfile = StoveProfileManager.updateProfileAlertThreshold(
                ctx,
                activeStoveProfile.id,
                finalMinutes
            )
            com.example.stoveaide.StoveNotificationHelper.setAlertThresholdMinutes(finalMinutes)
            dialog.dismiss()
            renderStoveProfileBar()
        }

        dialog.show()
    }

    private fun bindActiveStoveListeners() {
        stoveDataListener?.remove()
        stoveDataListener = null
        realtimeMinutesListener?.remove()
        realtimeMinutesListener = null
        heartbeatListener?.remove()
        heartbeatListener = null
        offlineWatchdogRunnable?.let { offlineWatchdogHandler.removeCallbacks(it) }
        offlineWatchdogRunnable = null

        recentTempSamples.clear()
        recentGasSamples.clear()
        recentTimeLabels.clear()
        detailedSamples.clear()
        lastEsp32HeartbeatEpoch = 0L
        lastStoveData = null
        isDeviceCurrentlyOnline = true

        val deviceId = activeStoveProfile.deviceId

        // 1. Live ESP32 heartbeat listener + 3s watchdog for real-time offline detection
        val hbRef = FirestoreManager.realtimeDatabase?.getReference("devices/$deviceId/status/lastHeartbeat")
        val hbValueListener = object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                lastEsp32HeartbeatEpoch = (snapshot.value as? Number)?.toLong() ?: 0L
                evaluateDeviceOnlineState()
            }

            override fun onCancelled(error: DatabaseError) {}
        }
        hbRef?.addValueEventListener(hbValueListener)
        heartbeatListener = ListenerRegistration { hbRef?.removeEventListener(hbValueListener) }

        val ticker = object : Runnable {
            override fun run() {
                if (_binding == null) return
                evaluateDeviceOnlineState()
                offlineWatchdogHandler.postDelayed(this, 3000L)
            }
        }
        offlineWatchdogRunnable = ticker
        offlineWatchdogHandler.postDelayed(ticker, 3000L)

        stoveDataListener = FirestoreManager.listenToStoveData(deviceId) { stove ->
            UsageLogger.processStoveData(stove)
            lastStoveData = stove
            if (_binding == null) return@listenToStoveData
            val nowSec = System.currentTimeMillis() / 1000L
            val onlineNow = lastEsp32HeartbeatEpoch > 0L && (nowSec - lastEsp32HeartbeatEpoch) <= 18L
            isDeviceCurrentlyOnline = onlineNow
            if (!onlineNow) {
                renderDeviceOfflineUi()
                return@listenToStoveData
            }
            renderLiveStoveUi(stove)
            appendTrendSample(stove.temperatureCelsius, stove.gasLevelPpm.toFloat(), stove.flameDetected)
        }

        realtimeMinutesListener = FirestoreManager.listenToRealtimeMinutes(
            stoveId = deviceId,
            onUpdate = { minutes ->
                if (_binding == null) return@listenToRealtimeMinutes
                binding.tvTimerCount.setText(minutes.toString())
                binding.tvTimerCount.setSelection(binding.tvTimerCount.text.length)
                binding.tvTimerLabel.text = "Cooking duration"
            }
        )
    }

    private fun evaluateDeviceOnlineState() {
        if (_binding == null) return
        val nowSec = System.currentTimeMillis() / 1000L
        val onlineNow = lastEsp32HeartbeatEpoch > 0L && (nowSec - lastEsp32HeartbeatEpoch) <= 18L
        val ctx = context ?: return

        if (onlineNow) {
            binding.btnWifiPreference.text = "Wi-Fi"
            binding.btnWifiPreference.setTextColor(ContextCompat.getColor(ctx, R.color.brand_teal))
            if (!isDeviceCurrentlyOnline) {
                isDeviceCurrentlyOnline = true
                lastStoveData?.let { renderLiveStoveUi(it) }
            }
        } else {
            isDeviceCurrentlyOnline = false
            binding.btnWifiPreference.text = "Disconnected"
            binding.btnWifiPreference.setTextColor(ContextCompat.getColor(ctx, R.color.status_dangerous_red))
            renderDeviceOfflineUi()
        }
    }

    private fun renderDeviceOfflineUi() {
        val ctx = context ?: return
        binding.stoveGaugeView.progress = 0f
        binding.tvTimerLabel.text = "Monitoring Paused"

        binding.tvCard1Sub.text = "No Signal"
        binding.tvCard2Sub.text = "-- • No Signal"
        binding.tvCard3Sub.text = "-- • No Signal"

        binding.fireGaugeView.progress = 0f
        binding.fireGaugeView.primaryValueText = "--"
        binding.fireGaugeView.secondaryUnitText = "Disconnected"
        binding.fireGaugeView.accentColor = ContextCompat.getColor(ctx, R.color.status_dangerous_red)

        binding.gasGaugeView.progress = 0f
        binding.gasGaugeView.primaryValueText = "--"
        binding.gasGaugeView.secondaryUnitText = "Disconnected"
        binding.gasGaugeView.accentColor = ContextCompat.getColor(ctx, R.color.status_dangerous_red)

        binding.tvAlertTag.text = "SENSOR DISCONNECTED"
        binding.tvAlertTag.setTextColor(ContextCompat.getColor(ctx, R.color.status_dangerous_red))
        binding.tvAlertDesc.text = "${activeStoveProfile.name} (${activeStoveProfile.deviceId}) is disconnected — monitoring paused. Check power or Wi-Fi."
        activeAlertTag = ""
        activeAlertMessage = ""
        lastShownAlertSignature = ""
    }

    private fun togglePasswordVisibility(editText: android.widget.EditText, show: Boolean) {
        val selection = editText.selectionEnd.coerceAtLeast(0)
        editText.transformationMethod = if (show) {
            HideReturnsTransformationMethod.getInstance()
        } else {
            PasswordTransformationMethod.getInstance()
        }
        editText.setSelection(selection.coerceAtMost(editText.text?.length ?: 0))
    }

    private fun renderLiveStoveUi(stove: StoveData) {
        if (_binding == null) return
        val alertGoal = activeStoveProfile.alertThresholdMinutes.coerceAtLeast(1)
        binding.stoveGaugeView.progress = (stove.activeMinutes.toFloat() / alertGoal.toFloat()) * 100f
        binding.tvTimerLabel.text = if (stove.activeMinutes == 0 && !stove.flameDetected && !stove.lpgValveOpen) {
            "Stove Off • Monitoring"
        } else {
            "Cooking duration"
        }

        updateFireAndGasGauges(stove.flameDetected, stove.temperatureCelsius, stove.gasLevelPpm)

        binding.tvCard1Sub.text = when {
            stove.flameDetected -> "Flame Active"
            stove.lpgValveOpen -> "Flame Off"
            else -> "Stove Off"
        }

        val tempQuality = when {
            stove.temperatureCelsius >= 250f -> "High Spike"
            stove.temperatureCelsius >= 120f -> "Cooking"
            stove.temperatureCelsius > 0f -> "Normal"
            else -> "Standby"
        }
        binding.tvCard2Sub.text = "${stove.temperatureCelsius.toInt()}°C • $tempQuality"

        val gasQuality = when {
            stove.gasLevelPpm >= 400 -> "Leak Detected"
            stove.gasLevelPpm > 150 -> "Normal"
            else -> "Safe"
        }
        binding.tvCard3Sub.text = "${stove.gasLevelPpm} PPM • $gasQuality"

        val ctx = context ?: return
        val alertLimitLabel = StoveProfileManager.formatDurationLabel(alertGoal)
        val isHighHeat = stove.temperatureCelsius >= 250f
        val isGasLeak = stove.gasLevelPpm >= 400
        val isFlameout = stove.lpgValveOpen && !stove.flameDetected && stove.activeMinutes > 0
        val isLongerThanUsual = (stove.lpgValveOpen || stove.flameDetected) &&
            stove.activeMinutes >= (alertGoal * 0.75f).toInt().coerceAtLeast(1) &&
            !com.example.stoveaide.StoveNotificationHelper.isDurationAlertsMuted()

        if (!stove.lpgValveOpen && !stove.flameDetected && stove.activeMinutes == 0) {
            com.example.stoveaide.StoveNotificationHelper.setMuteDurationAlertsForSession(false)
        }

        var currentAlertKey = ""

        when {
            isGasLeak -> {
                currentAlertKey = "GAS_LEAK"
                activeAlertTag = "DANGER: GAS LEAK"
                activeAlertMessage = "High gas levels detected (${stove.gasLevelPpm} PPM). Please check your stove and ventilation."
                activeAlertIsDanger = true
                binding.tvAlertTag.text = activeAlertTag
                binding.tvAlertTag.setTextColor(ContextCompat.getColor(ctx, R.color.status_dangerous_red))
                binding.tvAlertDesc.text = "$activeAlertMessage Tap here to open Check-In."
            }
            isHighHeat -> {
                currentAlertKey = "HIGH_HEAT"
                activeAlertTag = "ATTENTION NEEDED: HIGH HEAT"
                activeAlertMessage = "High temperature spike detected (${stove.temperatureCelsius.toInt()}°C). Please check your burner."
                activeAlertIsDanger = true
                binding.tvAlertTag.text = activeAlertTag
                binding.tvAlertTag.setTextColor(ContextCompat.getColor(ctx, R.color.status_dangerous_red))
                binding.tvAlertDesc.text = "$activeAlertMessage Tap here to open Check-In."
            }
            isFlameout -> {
                currentAlertKey = "FLAMEOUT"
                activeAlertTag = "FLAMEOUT DETECTED"
                activeAlertMessage = "Gas valve is open but no flame is detected. Gas may be escaping — check your stove immediately."
                activeAlertIsDanger = true
                binding.tvAlertTag.text = activeAlertTag
                binding.tvAlertTag.setTextColor(ContextCompat.getColor(ctx, R.color.status_dangerous_red))
                binding.tvAlertDesc.text = "$activeAlertMessage Tap here to open Check-In."
            }
            isLongerThanUsual -> {
                currentAlertKey = "LONGER_THAN_USUAL"
                activeAlertTag = "LONGER THAN USUAL"
                activeAlertMessage = "The stove has been on ${stove.activeMinutes} min (alert limit: $alertLimitLabel). Confirm below if you are still actively cooking."
                activeAlertIsDanger = false
                binding.tvAlertTag.text = activeAlertTag
                binding.tvAlertTag.setTextColor(ContextCompat.getColor(ctx, R.color.brand_terracotta))
                binding.tvAlertDesc.text = "$activeAlertMessage Tap here to confirm monitoring."
            }
            (stove.lpgValveOpen || stove.flameDetected) && stove.activeMinutes > 0 -> {
                activeAlertTag = ""
                activeAlertMessage = ""
                binding.tvAlertTag.text = "STOVE ACTIVE"
                binding.tvAlertTag.setTextColor(ContextCompat.getColor(ctx, R.color.brand_teal))
                binding.tvAlertDesc.text = "Cooking in progress (${stove.activeMinutes} min). Alert limit is set to $alertLimitLabel."
            }
            stove.lpgValveOpen -> {
                activeAlertTag = ""
                activeAlertMessage = ""
                binding.tvAlertTag.text = "STOVE READY"
                binding.tvAlertTag.setTextColor(ContextCompat.getColor(ctx, R.color.brand_teal))
                binding.tvAlertDesc.text = "Gas valve is OPEN and ready for cooking."
            }
            stove.temperatureCelsius > 40f || stove.flameDetected -> {
                activeAlertTag = ""
                activeAlertMessage = ""
                binding.tvAlertTag.text = "STOVE COOLING"
                binding.tvAlertTag.setTextColor(ContextCompat.getColor(ctx, R.color.brand_terracotta))
                binding.tvAlertDesc.text = "Burner is cooling down (${stove.temperatureCelsius.toInt()}°C). StoveAide is still monitoring."
            }
            else -> {
                activeAlertTag = ""
                activeAlertMessage = ""
                binding.tvAlertTag.text = "STOVE OFF • MONITORING"
                binding.tvAlertTag.setTextColor(ContextCompat.getColor(ctx, R.color.brand_teal))
                binding.tvAlertDesc.text = "All sensors are normal and actively monitoring. Alert limit is set to $alertLimitLabel."
            }
        }

        // Auto-slide up the "I'm Monitoring" BottomSheet when a new warning condition triggers
        if (currentAlertKey.isNotEmpty() && currentAlertKey != lastShownAlertSignature) {
            lastShownAlertSignature = currentAlertKey
            val summary = "Temp: ${stove.temperatureCelsius.toInt()}°C • Gas: ${stove.gasLevelPpm} PPM • Time: ${stove.activeMinutes} min"
            (activity as? com.example.stoveaide.views.MainActivity)?.showMonitoringBottomSheet(
                alertTag = activeAlertTag,
                alertMessage = activeAlertMessage,
                telemetrySummary = summary,
                isDanger = activeAlertIsDanger
            )
        } else if (currentAlertKey.isEmpty()) {
            lastShownAlertSignature = ""
        }
    }

    override fun onResume() {
        super.onResume()
        loadUserProfile()
    }

    private fun loadUserProfile() {
        val ctx = context ?: return
        FirestoreManager.loadCurrentUserProfile(ctx) { user ->
            if (_binding == null) return@loadCurrentUserProfile
            val firstName = when {
                user.firstName.isNotBlank() -> user.firstName
                user.fullName.isNotBlank() -> user.fullName.split(" ").firstOrNull() ?: "User"
                else -> "User"
            }
            binding.tvWelcomeTitle.text = "Welcome, $firstName"

            val initials = when {
                user.firstName.isNotBlank() && user.lastName.isNotBlank() -> {
                    "${user.firstName.first()}${user.lastName.first()}".uppercase()
                }
                user.fullName.isNotBlank() -> {
                    val parts = user.fullName.trim().split(" ")
                    if (parts.size >= 2) {
                        "${parts[0].firstOrNull() ?: ""}${parts[1].firstOrNull() ?: ""}".uppercase()
                    } else {
                        user.fullName.take(2).uppercase()
                    }
                }
                user.firstName.isNotBlank() -> user.firstName.take(2).uppercase()
                else -> "U"
            }
            if (initials.isNotEmpty()) {
                binding.tvProfileBadge.text = initials
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        offlineWatchdogRunnable?.let { offlineWatchdogHandler.removeCallbacks(it) }
        offlineWatchdogRunnable = null
        heartbeatListener?.remove()
        heartbeatListener = null
        stoveDataListener?.remove()
        stoveDataListener = null
        realtimeMinutesListener?.remove()
        realtimeMinutesListener = null
        _binding = null
    }
}
