package com.example.stoveaide.fragments

import android.app.AlertDialog
import android.os.Bundle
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
import com.example.stoveaide.data.UsageLogger
import com.example.stoveaide.databinding.DialogAddStoveBinding
import com.example.stoveaide.databinding.FragmentDashboardBinding
import com.example.stoveaide.models.DiscoveredEsp32
import com.example.stoveaide.models.StoveProfile
import com.google.firebase.firestore.ListenerRegistration
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class DashboardFragment : Fragment() {

    private var _binding: FragmentDashboardBinding? = null
    private val binding get() = _binding!!
    private var stoveDataListener: ListenerRegistration? = null
    private var realtimeMinutesListener: ListenerRegistration? = null

    private val recentTempSamples = ArrayDeque<Float>()
    private val recentGasSamples = ArrayDeque<Float>()
    private val recentTimeLabels = ArrayDeque<String>()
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

        // Button Listeners
        binding.btnCheckIn.setOnClickListener {
            FirestoreManager.checkInStove(activeStoveProfile.deviceId, currentMinutes = 0)
            Toast.makeText(context, "Timer reset! ${activeStoveProfile.name} confirmed.", Toast.LENGTH_SHORT).show()
        }

        binding.btnShutOff.setOnClickListener {
            FirestoreManager.toggleLpgValve(activeStoveProfile.deviceId, openState = false)
            Toast.makeText(context, "Emergency signal sent to ${activeStoveProfile.name}: LPG Valve Cut Off!", Toast.LENGTH_LONG).show()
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
            tempC > 0f -> "Cooling"
            else -> "Standby"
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

    private fun appendTrendSample(tempC: Float, gasPpm: Float) {
        val maxSamples = 8
        val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())
        if (recentTempSamples.size >= maxSamples) {
            recentTempSamples.removeFirst()
            recentGasSamples.removeFirst()
            recentTimeLabels.removeFirst()
        }
        recentTempSamples.addLast(tempC)
        recentGasSamples.addLast(gasPpm)
        recentTimeLabels.addLast(timeFmt.format(Date()))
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

            if (!valid || chosenId.isNullOrBlank() || finalAlertMinutes == null) return@setOnClickListener

            activeStoveProfile = StoveProfileManager.addProfile(ctx, profileName, chosenId, finalAlertMinutes)
            com.example.stoveaide.StoveNotificationHelper.setAlertThresholdMinutes(finalAlertMinutes)
            dialog.dismiss()
            renderStoveProfileBar()
            bindActiveStoveListeners()
        }

        dialog.show()
        runScan()
    }

    private fun showEditAlertPreferenceDialog() {
        val ctx = context ?: return
        val dialogBinding = DialogAddStoveBinding.inflate(layoutInflater)
        dialogBinding.tvDialogTitle.text = "Alert Time for ${activeStoveProfile.name}"
        dialogBinding.tvDialogSubtitle.text =
            "Choose when StoveAide notifies your phone if ${activeStoveProfile.name} (${activeStoveProfile.deviceId}) stays on."
        dialogBinding.layoutDeviceSection.visibility = View.GONE
        dialogBinding.layoutProfileNameSection.visibility = View.GONE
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

        recentTempSamples.clear()
        recentGasSamples.clear()
        recentTimeLabels.clear()

        val deviceId = activeStoveProfile.deviceId

        stoveDataListener = FirestoreManager.listenToStoveData(deviceId) { stove ->
            UsageLogger.processStoveData(stove)
            if (_binding == null) return@listenToStoveData
            val alertGoal = activeStoveProfile.alertThresholdMinutes.coerceAtLeast(1)
            binding.stoveGaugeView.progress = (stove.activeMinutes.toFloat() / alertGoal.toFloat()) * 100f

            updateFireAndGasGauges(stove.flameDetected, stove.temperatureCelsius, stove.gasLevelPpm)
            appendTrendSample(stove.temperatureCelsius, stove.gasLevelPpm.toFloat())

            binding.tvCard1Sub.text = when {
                stove.flameDetected -> "Flame Active"
                stove.lpgValveOpen -> "Flame Off"
                stove.temperatureCelsius > 0f -> "Standby"
                else -> "Standby"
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

            when {
                stove.gasLevelPpm >= 400 -> {
                    binding.tvAlertTag.text = "DANGER: GAS LEAK"
                    binding.tvAlertDesc.text = "High gas levels detected (${stove.gasLevelPpm} PPM). Please turn off your stove and check ventilation."
                }
                stove.temperatureCelsius >= 250f -> {
                    binding.tvAlertTag.text = "ATTENTION NEEDED"
                    binding.tvAlertDesc.text = "High temperature spike detected (${stove.temperatureCelsius.toInt()}°C). Please check your burner."
                }
                stove.lpgValveOpen && !stove.flameDetected && stove.activeMinutes > 0 -> {
                    binding.tvAlertTag.text = "FLAMEOUT DETECTED"
                    binding.tvAlertDesc.text = "Gas valve is open but no flame is detected. Gas may be escaping."
                }
                stove.lpgValveOpen && stove.activeMinutes > 0 -> {
                    binding.tvAlertTag.text = if (stove.activeMinutes >= 14) "ATTENTION NEEDED" else "STOVE ACTIVE"
                    binding.tvAlertDesc.text = "The stove has been on ${stove.activeMinutes} min. You'll get an alert at ${stove.maxAlertMinutes} min if unattended."
                }
                stove.lpgValveOpen -> {
                    binding.tvAlertTag.text = "STOVE READY"
                    binding.tvAlertDesc.text = "Gas valve is OPEN and ready for cooking."
                }
                stove.temperatureCelsius > 0f || stove.flameDetected -> {
                    binding.tvAlertTag.text = "STOVE COOLING"
                    binding.tvAlertDesc.text = "Safety solenoid valve is CLOSED. Burner is cooling down."
                }
                else -> {
                    binding.tvAlertTag.text = "STOVE STANDBY"
                    binding.tvAlertDesc.text = "No stove activity recorded. Turn on your stove or use the dashboard simulator to start monitoring."
                }
            }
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
        stoveDataListener?.remove()
        stoveDataListener = null
        realtimeMinutesListener?.remove()
        realtimeMinutesListener = null
        _binding = null
    }
}
