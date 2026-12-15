package com.example.stoveaide.fragments

import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.example.stoveaide.R
import com.example.stoveaide.data.StoveProfileManager
import com.example.stoveaide.data.StoveRepository
import com.example.stoveaide.databinding.FragmentHistoryBinding
import com.example.stoveaide.databinding.ItemStoveCalendarLogBinding
import com.example.stoveaide.models.StoveUsageLog
import com.example.stoveaide.views.DaysUsageActivity

class HistoryFragment : Fragment() {

    private var _binding: FragmentHistoryBinding? = null
    private val binding get() = _binding!!

    private var currentStoveId: String = StoveRepository.DEFAULT_STOVE_ID
    private var allLogs: List<StoveUsageLog> = emptyList()
    private var isSelectionMode: Boolean = false
    private val selectedLogIds = linkedSetOf<String>()

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentHistoryBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        setupSelectionControls()
        loadCalendarLogs()
    }

    private fun setupSelectionControls() {
        binding.btnEnterSelect.setOnClickListener {
            if (allLogs.isNotEmpty()) {
                isSelectionMode = true
                renderLogs()
            }
        }

        binding.btnCancelSelect.setOnClickListener {
            exitSelectionMode()
        }

        binding.btnSelectAll.setOnClickListener {
            if (selectedLogIds.size == allLogs.size && allLogs.isNotEmpty()) {
                selectedLogIds.clear()
            } else {
                selectedLogIds.clear()
                allLogs.forEach { selectedLogIds.add(it.id) }
            }
            renderLogs()
        }

        binding.btnDeleteSelected.setOnClickListener {
            val count = selectedLogIds.size
            if (count == 0) return@setOnClickListener
            AlertDialog.Builder(requireContext())
                .setTitle("Delete $count Usage ${if (count == 1) "Entry" else "Entries"}?")
                .setMessage("Are you sure you want to permanently delete the selected usage ${if (count == 1) "entry" else "entries"}? This action cannot be undone.")
                .setPositiveButton("Delete") { dialog, _ ->
                    dialog.dismiss()
                    val idsToDelete = selectedLogIds.toList()
                    // Optimistically update local list & UI immediately so refresh is guaranteed
                    allLogs = allLogs.filterNot { it.id in idsToDelete }
                    exitSelectionMode()
                    StoveRepository.deleteUsageLogsBatch(idsToDelete, currentStoveId) {
                        activity?.runOnUiThread {
                            if (_binding != null) renderLogs()
                        }
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun exitSelectionMode() {
        isSelectionMode = false
        selectedLogIds.clear()
        renderLogs()
    }

    private fun loadCalendarLogs() {
        val activeStove = StoveProfileManager.getActiveProfile(requireContext())
        currentStoveId = activeStove.deviceId
        listenToUsageLogs(currentStoveId)
    }

    private fun listenToUsageLogs(stoveId: String) {
        StoveRepository.listenToUsageLogs(stoveId) { logs ->
            if (_binding == null) return@listenToUsageLogs
            allLogs = logs
            // Prune any selected IDs that no longer exist
            val validIds = logs.map { it.id }.toSet()
            selectedLogIds.retainAll(validIds)
            if (logs.isEmpty() && isSelectionMode) {
                isSelectionMode = false
            }
            renderLogs()
        }
    }

    private fun renderLogs() {
        if (_binding == null) return

        // Header / Selection Bar state
        if (isSelectionMode) {
            binding.layoutNormalHeader.visibility = View.GONE
            binding.layoutSelectionBar.visibility = View.VISIBLE
            binding.tvSelectedCount.text = "${selectedLogIds.size} selected"
            binding.btnSelectAll.text =
                if (selectedLogIds.size == allLogs.size && allLogs.isNotEmpty()) "Deselect All" else "Select All"
            binding.btnDeleteSelected.alpha = if (selectedLogIds.isNotEmpty()) 1f else 0.4f
            binding.btnDeleteSelected.isEnabled = selectedLogIds.isNotEmpty()
        } else {
            binding.layoutNormalHeader.visibility = View.VISIBLE
            binding.layoutSelectionBar.visibility = View.GONE
            binding.btnEnterSelect.visibility = if (allLogs.isNotEmpty()) View.VISIBLE else View.GONE
        }

        binding.containerTodayLogs.removeAllViews()
        binding.containerLastWeekLogs.removeAllViews()

        val todayLogs = allLogs.filter { it.section.equals("Today", ignoreCase = true) }
        val pastLogs = allLogs.filter { !it.section.equals("Today", ignoreCase = true) }

        if (allLogs.isEmpty()) {
            binding.cardUsageOverview.visibility = View.GONE
            binding.layoutEmptyHistory.visibility = View.VISIBLE
            binding.tvSectionToday.visibility = View.GONE
            binding.tvSectionLastWeek.visibility = View.GONE
            binding.dividerSections.visibility = View.GONE
        } else {
            binding.layoutEmptyHistory.visibility = View.GONE
            binding.cardUsageOverview.visibility = View.VISIBLE

            val chronological = allLogs.take(7).reversed()
            val durations = chronological.map { it.durationMinutes.toFloat() }
            val labels = chronological.map {
                it.dateShort.ifBlank { it.dateLabel.take(6) }
            }
            val totalMin = allLogs.sumOf { it.durationMinutes }
            binding.tvTotalMinutesBadge.text = "$totalMin min total"
            binding.usageTrendChart.lineColor = ContextCompat.getColor(requireContext(), R.color.brand_teal)
            binding.usageTrendChart.setChartData(durations, labels, suggestedMaxY = 30f)

            if (todayLogs.isEmpty()) {
                binding.tvSectionToday.visibility = View.GONE
            } else {
                binding.tvSectionToday.visibility = View.VISIBLE
                todayLogs.forEach { log ->
                    binding.containerTodayLogs.addView(createLogCardView(log))
                }
            }

            if (pastLogs.isEmpty()) {
                binding.tvSectionLastWeek.visibility = View.GONE
                binding.dividerSections.visibility = View.GONE
            } else {
                binding.tvSectionLastWeek.visibility = View.VISIBLE
                binding.dividerSections.visibility = View.VISIBLE
                pastLogs.forEach { log ->
                    binding.containerLastWeekLogs.addView(createLogCardView(log))
                }
            }
        }
    }

    private fun createLogCardView(log: StoveUsageLog): View {
        val itemBinding = ItemStoveCalendarLogBinding.inflate(layoutInflater, null, false)
        val isSelected = selectedLogIds.contains(log.id)

        itemBinding.tvDate.text = log.dateLabel
        itemBinding.tvStatus.text = log.status

        val statusColor = when (log.status.lowercase()) {
            "safe" -> ContextCompat.getColor(requireContext(), R.color.status_safe_green)
            "dangerous" -> ContextCompat.getColor(requireContext(), R.color.status_dangerous_red)
            else -> ContextCompat.getColor(requireContext(), R.color.status_normal_blue)
        }
        itemBinding.tvStatus.setTextColor(statusColor)

        itemBinding.tvUsageTime.text =
            "Usage Time: ${log.startTime} - ${log.endTime} (${log.durationMinutes} minutes)"

        itemBinding.cbSelect.visibility = if (isSelectionMode) View.VISIBLE else View.GONE
        itemBinding.cbSelect.isChecked = isSelected
        itemBinding.root.alpha = if (isSelectionMode && isSelected) 0.92f else 1f
        itemBinding.root.setBackgroundResource(
            if (isSelectionMode && isSelected) R.drawable.bg_input_outlined_error else R.drawable.bg_card_golden_border
        )

        itemBinding.root.setOnClickListener {
            if (isSelectionMode) {
                toggleSelection(log.id)
            } else {
                val intent = Intent(requireContext(), DaysUsageActivity::class.java).apply {
                    putExtra(DaysUsageActivity.EXTRA_LOG, log)
                }
                startActivity(intent)
            }
        }

        itemBinding.root.setOnLongClickListener {
            if (!isSelectionMode) {
                isSelectionMode = true
                selectedLogIds.add(log.id)
                renderLogs()
            } else {
                toggleSelection(log.id)
            }
            true
        }

        return itemBinding.root
    }

    private fun toggleSelection(logId: String) {
        if (!selectedLogIds.add(logId)) {
            selectedLogIds.remove(logId)
        }
        renderLogs()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
