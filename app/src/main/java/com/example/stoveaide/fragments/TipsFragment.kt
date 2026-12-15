package com.example.stoveaide.fragments

import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.example.stoveaide.R
import com.example.stoveaide.data.StoveProfileManager
import com.example.stoveaide.data.StoveRepository
import com.example.stoveaide.databinding.FragmentTipsBinding
import com.example.stoveaide.databinding.ItemNotificationCardBinding
import com.example.stoveaide.models.NotificationItem
import com.example.stoveaide.views.NotificationDetailActivity

class TipsFragment : Fragment() {

    private enum class SortField { TIME, TYPE }

    private enum class NotificationType(val label: String, val colorRes: Int) {
        ALL("All", R.color.text_primary),
        TIME_ACTIVE("Time Active", R.color.brand_teal),
        HIGH_HEAT("High Heat", R.color.accent_orange),
        GAS_LEAK("Gas Leak", R.color.status_dangerous_red),
        FLAMEOUT("Flameout", R.color.brand_terracotta),
        OFFLINE("Device Offline", R.color.status_dangerous_red),
        GENERAL("Safety Alert", R.color.text_secondary)
    }

    private var _binding: FragmentTipsBinding? = null
    private val binding get() = _binding!!

    private var currentStoveId: String = StoveRepository.DEFAULT_STOVE_ID
    private var allNotifications: List<NotificationItem> = emptyList()
    private var visibleNotifications: List<NotificationItem> = emptyList()
    private var sortField: SortField = SortField.TIME
    private var isAscending: Boolean = false
    private var selectedFilter: NotificationType = NotificationType.ALL

    private var isSelectionMode: Boolean = false
    private val selectedNotifIds = linkedSetOf<String>()

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentTipsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        setupControls()
        setupSelectionControls()
        updateControlStyles()
        loadNotifications()
    }

    private fun setupControls() {
        binding.btnSortTime.setOnClickListener {
            sortField = SortField.TIME
            updateControlStyles()
            renderNotifications()
        }

        binding.btnSortType.setOnClickListener {
            sortField = SortField.TYPE
            updateControlStyles()
            renderNotifications()
        }

        binding.btnSortOrder.setOnClickListener {
            isAscending = !isAscending
            updateControlStyles()
            renderNotifications()
        }

        binding.chipFilterAll.setOnClickListener { selectFilter(NotificationType.ALL) }
        binding.chipFilterTimeActive.setOnClickListener { selectFilter(NotificationType.TIME_ACTIVE) }
        binding.chipFilterHighHeat.setOnClickListener { selectFilter(NotificationType.HIGH_HEAT) }
        binding.chipFilterGasLeak.setOnClickListener { selectFilter(NotificationType.GAS_LEAK) }
        binding.chipFilterFlameout.setOnClickListener { selectFilter(NotificationType.FLAMEOUT) }
        binding.chipFilterOffline.setOnClickListener { selectFilter(NotificationType.OFFLINE) }
        binding.chipFilterGeneral.setOnClickListener { selectFilter(NotificationType.GENERAL) }
    }

    private fun setupSelectionControls() {
        binding.btnEnterSelect.setOnClickListener {
            if (visibleNotifications.isNotEmpty()) {
                isSelectionMode = true
                renderNotifications()
            }
        }

        binding.btnCancelSelect.setOnClickListener {
            exitSelectionMode()
        }

        binding.btnSelectAll.setOnClickListener {
            val visibleIds = visibleNotifications.map { it.id }
            val allVisibleSelected = visibleIds.isNotEmpty() && visibleIds.all { it in selectedNotifIds }
            if (allVisibleSelected) {
                selectedNotifIds.removeAll(visibleIds.toSet())
            } else {
                selectedNotifIds.addAll(visibleIds)
            }
            renderNotifications()
        }

        binding.btnDeleteSelected.setOnClickListener {
            val count = selectedNotifIds.size
            if (count == 0) return@setOnClickListener
            AlertDialog.Builder(requireContext())
                .setTitle("Delete $count ${if (count == 1) "Notification" else "Notifications"}?")
                .setMessage("Are you sure you want to permanently delete the selected ${if (count == 1) "notification" else "notifications"}? This action cannot be undone.")
                .setPositiveButton("Delete") { dialog, _ ->
                    dialog.dismiss()
                    val idsToDelete = selectedNotifIds.toList()
                    // Optimistically update local list & UI immediately so refresh is guaranteed
                    allNotifications = allNotifications.filterNot { it.id in idsToDelete }
                    exitSelectionMode()
                    StoveRepository.deleteNotificationsBatch(idsToDelete, currentStoveId) {
                        activity?.runOnUiThread {
                            if (_binding != null) renderNotifications()
                        }
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun exitSelectionMode() {
        isSelectionMode = false
        selectedNotifIds.clear()
        renderNotifications()
    }

    private fun selectFilter(type: NotificationType) {
        selectedFilter = type
        updateControlStyles()
        renderNotifications()
    }

    private fun updateControlStyles() {
        val ctx = context ?: return

        applyPillState(binding.btnSortTime, sortField == SortField.TIME)
        applyPillState(binding.btnSortType, sortField == SortField.TYPE)

        binding.btnSortOrder.text = when (sortField) {
            SortField.TIME -> if (isAscending) "Oldest ↑" else "Newest ↓"
            SortField.TYPE -> if (isAscending) "A → Z ↑" else "Z → A ↓"
        }
        binding.btnSortOrder.setTextColor(ContextCompat.getColor(ctx, R.color.brand_terracotta))

        applyPillState(binding.chipFilterAll, selectedFilter == NotificationType.ALL)
        applyPillState(binding.chipFilterTimeActive, selectedFilter == NotificationType.TIME_ACTIVE)
        applyPillState(binding.chipFilterHighHeat, selectedFilter == NotificationType.HIGH_HEAT)
        applyPillState(binding.chipFilterGasLeak, selectedFilter == NotificationType.GAS_LEAK)
        applyPillState(binding.chipFilterFlameout, selectedFilter == NotificationType.FLAMEOUT)
        applyPillState(binding.chipFilterOffline, selectedFilter == NotificationType.OFFLINE)
        applyPillState(binding.chipFilterGeneral, selectedFilter == NotificationType.GENERAL)
    }

    private fun applyPillState(view: TextView, selected: Boolean) {
        val ctx = context ?: return
        if (selected) {
            view.setBackgroundResource(R.drawable.bg_pill_black)
            view.setTextColor(ContextCompat.getColor(ctx, R.color.white))
        } else {
            view.setBackgroundResource(R.drawable.bg_pill_white)
            view.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
        }
    }

    private fun classifyNotification(notif: NotificationItem): NotificationType {
        val msg = notif.message.lowercase()
        return when {
            msg.contains("offline") || msg.contains("disconnected") || msg.contains("unreachable") -> NotificationType.OFFLINE
            msg.contains("flameout") || msg.contains("no flame") || msg.contains("flame off") -> NotificationType.FLAMEOUT
            msg.contains("gas") || msg.contains("ppm") || msg.contains("lpg") || msg.contains("leak") -> NotificationType.GAS_LEAK
            msg.contains("heat") || msg.contains("temp") || msg.contains("°c") || msg.contains("overheat") -> NotificationType.HIGH_HEAT
            msg.contains("active for") || msg.contains("hour") || msg.contains("minute") || msg.contains("unattended") || msg.contains("longer than usual") -> NotificationType.TIME_ACTIVE
            else -> NotificationType.GENERAL
        }
    }

    private fun loadNotifications() {
        val activeStove = StoveProfileManager.getActiveProfile(requireContext())
        currentStoveId = activeStove.deviceId
        listenToNotifications(currentStoveId)
    }

    private fun listenToNotifications(stoveId: String) {
        StoveRepository.listenToNotifications(stoveId) { items ->
            if (_binding == null) return@listenToNotifications
            allNotifications = items
            val validIds = items.map { it.id }.toSet()
            selectedNotifIds.retainAll(validIds)
            if (items.isEmpty() && isSelectionMode) {
                isSelectionMode = false
            }
            renderNotifications()
        }
    }

    private fun renderNotifications() {
        if (_binding == null) return

        val filtered = if (selectedFilter == NotificationType.ALL) {
            allNotifications
        } else {
            allNotifications.filter { classifyNotification(it) == selectedFilter }
        }

        val sorted = when (sortField) {
            SortField.TIME -> if (isAscending) {
                filtered.sortedBy { it.timestamp }
            } else {
                filtered.sortedByDescending { it.timestamp }
            }
            SortField.TYPE -> if (isAscending) {
                filtered.sortedWith(
                    compareBy<NotificationItem> { classifyNotification(it).label }
                        .thenByDescending { it.timestamp }
                )
            } else {
                filtered.sortedWith(
                    compareByDescending<NotificationItem> { classifyNotification(it).label }
                        .thenByDescending { it.timestamp }
                )
            }
        }
        visibleNotifications = sorted

        // Header / Selection Bar state
        if (isSelectionMode) {
            binding.layoutNormalHeader.visibility = View.GONE
            binding.layoutSelectionBar.visibility = View.VISIBLE
            binding.tvSelectedCount.text = "${selectedNotifIds.size} selected"
            val allVisibleSelected =
                sorted.isNotEmpty() && sorted.all { it.id in selectedNotifIds }
            binding.btnSelectAll.text = if (allVisibleSelected) "Deselect All" else "Select All"
            binding.btnDeleteSelected.alpha = if (selectedNotifIds.isNotEmpty()) 1f else 0.4f
            binding.btnDeleteSelected.isEnabled = selectedNotifIds.isNotEmpty()
        } else {
            binding.layoutNormalHeader.visibility = View.VISIBLE
            binding.layoutSelectionBar.visibility = View.GONE
            binding.btnEnterSelect.visibility = if (sorted.isNotEmpty()) View.VISIBLE else View.GONE
        }

        val totalCount = allNotifications.size
        val shownCount = sorted.size
        binding.tvNotifCount.text = if (selectedFilter == NotificationType.ALL) {
            "$shownCount alert${if (shownCount == 1) "" else "s"}"
        } else {
            "Showing $shownCount of $totalCount • ${selectedFilter.label}"
        }

        binding.containerNotifications.removeAllViews()
        if (sorted.isEmpty()) {
            binding.layoutEmptyNotifications.visibility = View.VISIBLE
            if (allNotifications.isEmpty()) {
                binding.tvEmptyTitle.text = "No Safety Alerts Yet"
                binding.tvEmptyDesc.text =
                    "Your stove is safe and clear! High heat spikes, gas leaks, and unattended timer reminders will show up here."
            } else {
                binding.tvEmptyTitle.text = "No ${selectedFilter.label} Alerts"
                binding.tvEmptyDesc.text =
                    "There are no notifications matching \"${selectedFilter.label}\". Tap All to view every alert."
            }
        } else {
            binding.layoutEmptyNotifications.visibility = View.GONE
            sorted.forEach { notif ->
                binding.containerNotifications.addView(createNotificationCard(notif))
            }
        }
    }

    private fun createNotificationCard(notif: NotificationItem): View {
        val itemBinding = ItemNotificationCardBinding.inflate(layoutInflater, null, false)
        val type = classifyNotification(notif)
        val isSelected = selectedNotifIds.contains(notif.id)

        itemBinding.tvNotifDate.text = notif.dateLabel
        itemBinding.tvNotifTime.text = notif.timeLabel
        itemBinding.tvNotifType.text = type.label
        itemBinding.tvNotifType.setTextColor(ContextCompat.getColor(requireContext(), type.colorRes))
        itemBinding.tvNotifMessage.text = notif.message

        if (notif.monitored) {
            itemBinding.tvMonitoredStatus.visibility = View.VISIBLE
            itemBinding.tvMonitoredStatus.text = if (notif.monitoredAt.isNotBlank()) {
                "✓ Monitored • ${notif.monitoredAt}"
            } else {
                "✓ Monitored"
            }
            itemBinding.tvMonitoredStatus.setBackgroundResource(R.drawable.bg_status_badge_online)
            itemBinding.tvMonitoredStatus.setTextColor(
                ContextCompat.getColor(requireContext(), R.color.status_online_text)
            )
        } else if (type != NotificationType.OFFLINE) {
            itemBinding.tvMonitoredStatus.visibility = View.VISIBLE
            itemBinding.tvMonitoredStatus.text = "Unconfirmed"
            itemBinding.tvMonitoredStatus.setBackgroundResource(R.drawable.bg_status_badge_warning)
            itemBinding.tvMonitoredStatus.setTextColor(
                ContextCompat.getColor(requireContext(), R.color.status_warn_text)
            )
        } else {
            itemBinding.tvMonitoredStatus.visibility = View.GONE
        }

        itemBinding.cbSelect.visibility = if (isSelectionMode) View.VISIBLE else View.GONE
        itemBinding.cbSelect.isChecked = isSelected
        itemBinding.root.alpha = if (isSelectionMode && isSelected) 0.92f else 1f
        itemBinding.root.setBackgroundResource(
            if (isSelectionMode && isSelected) R.drawable.bg_input_outlined_error else R.drawable.bg_card_golden_border
        )

        itemBinding.root.isClickable = true
        itemBinding.root.isFocusable = true
        itemBinding.root.setOnClickListener {
            if (isSelectionMode) {
                toggleSelection(notif.id)
            } else {
                val intent = Intent(requireContext(), NotificationDetailActivity::class.java).apply {
                    putExtra(NotificationDetailActivity.EXTRA_NOTIFICATION, notif)
                }
                startActivity(intent)
            }
        }

        itemBinding.root.setOnLongClickListener {
            if (!isSelectionMode) {
                isSelectionMode = true
                selectedNotifIds.add(notif.id)
                renderNotifications()
            } else {
                toggleSelection(notif.id)
            }
            true
        }

        return itemBinding.root
    }

    private fun toggleSelection(notifId: String) {
        if (!selectedNotifIds.add(notifId)) {
            selectedNotifIds.remove(notifId)
        }
        renderNotifications()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
