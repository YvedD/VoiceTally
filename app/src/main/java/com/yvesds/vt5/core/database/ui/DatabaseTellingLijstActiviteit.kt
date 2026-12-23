package com.yvesds.vt5.core.database.ui

import android.app.Dialog
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.yvesds.vt5.R
import com.yvesds.vt5.core.database.entities.TellingHeader
import com.yvesds.vt5.core.import.CsvImportPolicy
import com.yvesds.vt5.core.ui.DialogStyler
import com.yvesds.vt5.core.ui.ProgressDialogHelper
import com.yvesds.vt5.databinding.SchermDbTellingLijstBinding
import com.yvesds.vt5.features.telling.RoomTellingReopenLauncher
import com.yvesds.vt5.features.telling.TellingStatus
import kotlinx.coroutines.launch

class DatabaseTellingLijstActiviteit : AppCompatActivity() {

    private lateinit var binding: SchermDbTellingLijstBinding
    private lateinit var viewModel: DatabaseTellingLijstViewModel
    private lateinit var tellingenAdapter: TellingSessionAdapter

    private var progressDialog: Dialog? = null
    private var currentSiteOptions: List<SiteFilterOption> = emptyList()
    private var suppressSiteSelectionCallback = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = SchermDbTellingLijstBinding.inflate(layoutInflater)
        setContentView(binding.root)

        viewModel = ViewModelProvider(this)[DatabaseTellingLijstViewModel::class.java]

        setupViews()
        observeViewModel()
    }

    override fun onDestroy() {
        ProgressDialogHelper.dismissSafely(progressDialog)
        progressDialog = null
        super.onDestroy()
    }

    private fun setupViews() {
        binding.btnTerug.setOnClickListener { finish() }

        tellingenAdapter = TellingSessionAdapter(
            onClick = { telling ->
                if (viewModel.uiState.value.busyMessageResId != null) return@TellingSessionAdapter
                val intent = Intent(this, DatabaseTellingDetailActiviteit::class.java).apply {
                    putExtra("tellingid", telling.tellingid)
                }
                startActivity(intent)
            },
            onReopen = { telling ->
                if (viewModel.uiState.value.busyMessageResId != null) return@TellingSessionAdapter
                if (CsvImportPolicy.isUploadBlocked(telling.status, telling.bron)) return@TellingSessionAdapter
                showReopenConfirmDialog(telling)
            },
            onSelectionToggled = { tellingId, isChecked ->
                viewModel.toggleSelection(tellingId, isChecked)
            },
        )

        binding.rvTellingen.apply {
            layoutManager = LinearLayoutManager(this@DatabaseTellingLijstActiviteit)
            adapter = tellingenAdapter
        }

        binding.btnDeleteSelected.setOnClickListener {
            val selected = viewModel.getSelectedVisibleTellingIds()
            if (selected.isEmpty()) return@setOnClickListener
            showDeleteSelectedDialog(selected.size)
        }

        binding.btnUploadSelected.setOnClickListener {
            val selected = viewModel.getSelectedVisibleTellingIds()
            if (selected.isEmpty()) {
                Toast.makeText(this, getString(R.string.db_telling_upload_none), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            viewModel.uploadSelected()
        }

        binding.btnMarkUploadedSelected.setOnClickListener {
            val selected = viewModel.getSelectedVisibleTellingIds()
            if (selected.isEmpty()) {
                Toast.makeText(this, getString(R.string.db_telling_mark_uploaded_none), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            viewModel.markSelectedAsUploaded()
        }

        val sortChoices = resources.getStringArray(R.array.db_telling_sort_fields).toList()
        val sortAdapter = ArrayAdapter(this, R.layout.item_vt5_glass_dropdown, sortChoices).apply {
            setDropDownViewResource(R.layout.item_vt5_glass_dropdown)
        }
        binding.spinnerSortField.adapter = sortAdapter
        binding.spinnerSortField.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                val field = when (position) {
                    0 -> TellingSortField.TELLINGID
                    1 -> TellingSortField.ONLINEID
                    else -> TellingSortField.DATUM
                }
                viewModel.setSortField(field)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        binding.spinnerSiteFilter.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (suppressSiteSelectionCallback) return
                val selectedSiteId = currentSiteOptions.getOrNull(position)?.siteId
                viewModel.setSelectedSite(selectedSiteId)
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        binding.toggleSortDirection.setOnCheckedChangeListener { _, isChecked ->
            viewModel.setSortAsc(isChecked)
        }
    }

    private fun observeViewModel() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.uiState.collect { state ->
                        renderUiState(state)
                    }
                }
                launch {
                    viewModel.events.collect { event ->
                        handleEvent(event)
                    }
                }
            }
        }
    }

    private fun renderUiState(state: TellingLijstUiState) {
        tellingenAdapter.submitList(state.items)
        binding.tvEmptyState.isVisible = !state.isInitialLoading && state.items.isEmpty()

        syncSiteSpinner(state.siteOptions, state.selectedSiteId)

        val isBusy = state.busyMessageResId != null
        binding.btnDeleteSelected.isEnabled = !isBusy && state.selectedCount > 0
        binding.btnDeleteSelected.text = if (state.selectedCount > 0) {
            getString(R.string.db_telling_delete_selected_with_count, state.selectedCount)
        } else {
            getString(R.string.db_telling_delete_selected)
        }

        binding.btnUploadSelected.isEnabled = !isBusy && state.uploadableSelectedCount > 0
        binding.btnUploadSelected.text = if (state.uploadableSelectedCount > 0) {
            getString(R.string.db_telling_upload_selected_with_count, state.uploadableSelectedCount)
        } else {
            getString(R.string.db_telling_upload_selected)
        }

        binding.btnMarkUploadedSelected.isEnabled = !isBusy && state.markableSelectedCount > 0
        binding.btnMarkUploadedSelected.text = if (state.markableSelectedCount > 0) {
            getString(R.string.db_telling_mark_uploaded_selected_with_count, state.markableSelectedCount)
        } else {
            getString(R.string.db_telling_mark_uploaded_selected)
        }

        updateProgressDialog(state.busyMessageResId)
    }

    private fun syncSiteSpinner(siteOptions: List<SiteFilterOption>, selectedSiteId: String?) {
        if (siteOptions == currentSiteOptions) {
            val expectedIndex = siteOptions.indexOfFirst { it.siteId == selectedSiteId }.coerceAtLeast(0)
            if (siteOptions.isNotEmpty() && binding.spinnerSiteFilter.selectedItemPosition != expectedIndex) {
                suppressSiteSelectionCallback = true
                binding.spinnerSiteFilter.setSelection(expectedIndex, false)
                binding.spinnerSiteFilter.post { suppressSiteSelectionCallback = false }
            }
            return
        }

        currentSiteOptions = siteOptions
        val labels = siteOptions.map { it.label }
        val siteAdapter = ArrayAdapter(this, R.layout.item_vt5_glass_dropdown, labels).apply {
            setDropDownViewResource(R.layout.item_vt5_glass_dropdown)
        }

        suppressSiteSelectionCallback = true
        binding.spinnerSiteFilter.adapter = siteAdapter
        val targetIndex = siteOptions.indexOfFirst { it.siteId == selectedSiteId }.coerceAtLeast(0)
        if (siteOptions.isNotEmpty()) {
            binding.spinnerSiteFilter.setSelection(targetIndex, false)
        }
        binding.spinnerSiteFilter.post { suppressSiteSelectionCallback = false }
    }

    private fun updateProgressDialog(busyMessageResId: Int?) {
        if (busyMessageResId == null) {
            ProgressDialogHelper.dismissSafely(progressDialog)
            progressDialog = null
            return
        }
        if (isFinishing || isDestroyed) return
        val message = getString(busyMessageResId)
        val existing = progressDialog
        if (existing != null && existing.isShowing) {
            ProgressDialogHelper.updateMessage(existing, message)
        } else {
            progressDialog = ProgressDialogHelper.show(this, message)
        }
    }

    private fun handleEvent(event: TellingLijstEvent) {
        if (isFinishing || isDestroyed) return
        when (event) {
            is TellingLijstEvent.ShowToast -> {
                val duration = if (event.isLong) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
                Toast.makeText(this, event.message, duration).show()
            }
            is TellingLijstEvent.ShowDialog -> {
                showGlassAlertDialog(
                    title = event.title,
                    message = event.message,
                )
            }
            is TellingLijstEvent.ShowActiveConflictDialog -> {
                val summary = formatUnfinishedSummaryList(event.otherUnfinished)
                val message = getString(
                    R.string.db_telling_reopen_conflict_msg,
                    event.targetTellingId,
                    event.otherUnfinished.size,
                    summary,
                )
                if (event.otherUnfinished.size == 1) {
                    val activeHeader = event.otherUnfinished.first()
                    showGlassAlertDialog(
                        title = getString(R.string.db_telling_reopen_conflict_title),
                        message = message,
                        positiveText = getString(R.string.db_telling_reopen_conflict_open_active, activeHeader.tellingid),
                        showCancel = true,
                        onPositive = {
                            val intent = Intent(this, DatabaseTellingDetailActiviteit::class.java).apply {
                                putExtra("tellingid", activeHeader.tellingid)
                            }
                            startActivity(intent)
                        },
                    )
                } else {
                    showGlassAlertDialog(
                        title = getString(R.string.db_telling_reopen_conflict_title),
                        message = message,
                    )
                }
            }
            is TellingLijstEvent.ConfirmMultiUnfinishedReopen -> {
                val summary = formatUnfinishedSummaryList(event.allUnfinished)
                showGlassAlertDialog(
                    title = getString(R.string.db_telling_multi_unfinished_title),
                    message = getString(
                        R.string.db_telling_multi_unfinished_msg,
                        event.allUnfinished.size,
                        summary,
                        event.targetHeader.tellingid,
                    ),
                    positiveText = getString(R.string.db_telling_multi_unfinished_proceed, event.targetHeader.tellingid),
                    showCancel = true,
                    onPositive = {
                        viewModel.prepareReopen(event.targetHeader, confirmedMultiUnfinished = true)
                    },
                )
            }
            is TellingLijstEvent.LaunchReopen -> {
                lifecycleScope.launch {
                    RoomTellingReopenLauncher.launch(
                        activity = this@DatabaseTellingLijstActiviteit,
                        header = event.header,
                        records = event.records,
                        finishCurrent = true,
                    )
                }
            }
        }
    }

    private fun formatUnfinishedSummaryList(headers: List<TellingHeader>): String {
        val visible = headers.take(8)
        return buildString {
            visible.forEachIndexed { index, h ->
                if (index > 0) append("\n")
                val dateText = DatabaseEditorFormHelper.formatEpochDisplay(h.begintijd).ifBlank { "-" }
                val recCount = h.nrec.trim().ifBlank { "0" }
                val status = TellingStatus.normalize(h.status)
                append("• #${h.tellingid} — $dateText ($recCount rec, $status)")
            }
            if (headers.size > visible.size) {
                append("\n… (+${headers.size - visible.size})")
            }
        }
    }

    private fun showReopenConfirmDialog(telling: TellingHeader) {
        showGlassAlertDialog(
            title = getString(R.string.db_telling_reopen_title),
            message = getString(R.string.db_telling_reopen_message, telling.tellingid),
            positiveText = getString(R.string.db_telling_reopen_button),
            showCancel = true,
            onPositive = { viewModel.prepareReopen(telling) },
        )
    }

    private fun showDeleteSelectedDialog(selectedCount: Int) {
        showGlassAlertDialog(
            title = getString(R.string.db_telling_delete_confirm_title),
            message = getString(R.string.db_telling_delete_confirm_msg, selectedCount),
            positiveText = getString(R.string.db_telling_delete_selected),
            showCancel = true,
            onPositive = { viewModel.deleteSelected() },
        )
    }

    private fun showGlassAlertDialog(
        title: String,
        message: String,
        positiveText: String = getString(android.R.string.ok),
        showCancel: Boolean = false,
        onPositive: (() -> Unit)? = null,
    ) {
        if (isFinishing || isDestroyed) return
        val builder = AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(positiveText) { _, _ -> onPositive?.invoke() }
        if (showCancel) {
            builder.setNegativeButton(android.R.string.cancel, null)
        }
        val dialog = builder.create()
        dialog.show()
        DialogStyler.apply(dialog)
    }
}
