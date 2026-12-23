package com.yvesds.vt5.core.database.ui

import android.app.Dialog
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.tabs.TabLayout
import com.yvesds.vt5.R
import com.yvesds.vt5.core.database.entities.TellingHeader
import com.yvesds.vt5.core.database.entities.Waarneming
import com.yvesds.vt5.core.ui.DialogStyler
import com.yvesds.vt5.core.ui.ProgressDialogHelper
import com.yvesds.vt5.databinding.SchermDbTellingDetailBinding
import com.yvesds.vt5.features.telling.RoomTellingReopenLauncher
import com.yvesds.vt5.features.telling.TellingStatus
import kotlinx.coroutines.launch

class DatabaseTellingDetailActiviteit : AppCompatActivity() {

    private lateinit var binding: SchermDbTellingDetailBinding
    private lateinit var viewModel: DatabaseTellingDetailViewModel
    private lateinit var waarnemingAdapter: WaarnemingDetailAdapter

    private var currentTellingId: String? = null
    private var progressDialog: Dialog? = null
    private var hasPopulatedMetadataForm = false
    private var notFoundHandled = false
    private var extraMetadataExpanded = false

    private var selectedBeginEpochSec: Long? = null
    private var selectedEndEpochSec: Long? = null
    private var selectedTelpostId: String = ""
    private var selectedTypeTelling: String = ""
    private var selectedStatus: String = TellingStatus.ACTIEF
    private var selectedWindrichting: String = ""
    private var selectedWindkracht: String = ""
    private var selectedBewolking: String = ""
    private var selectedNeerslag: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = SchermDbTellingDetailBinding.inflate(layoutInflater)
        setContentView(binding.root)

        currentTellingId = intent.getStringExtra("tellingid")?.trim()?.takeIf { it.isNotEmpty() }
        if (currentTellingId == null) {
            Toast.makeText(this, getString(R.string.db_detail_not_found), Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        viewModel = ViewModelProvider(this)[DatabaseTellingDetailViewModel::class.java]
        viewModel.initTelling(currentTellingId!!)

        setupTabsIfPhone()
        setupRecordsList()
        setupActions()
        observeViewModel()
    }

    override fun onDestroy() {
        ProgressDialogHelper.dismissSafely(progressDialog)
        progressDialog = null
        super.onDestroy()
    }

    private fun setupTabsIfPhone() {
        if (!binding.tabLayout.isVisible) return

        binding.tabLayout.removeAllTabs()
        binding.tabLayout.addTab(
            binding.tabLayout.newTab().setText(getString(R.string.db_detail_tab_records, 0)),
            true,
        )
        binding.tabLayout.addTab(
            binding.tabLayout.newTab().setText(getString(R.string.db_detail_tab_metadata)),
            false,
        )

        binding.layoutRecordsPane.isVisible = true
        binding.scrollMetadata.isVisible = false

        binding.tabLayout.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab?) {
                val showRecords = (tab?.position ?: 0) == 0
                binding.layoutRecordsPane.isVisible = showRecords
                binding.scrollMetadata.isVisible = !showRecords
            }

            override fun onTabUnselected(tab: TabLayout.Tab?) {}
            override fun onTabReselected(tab: TabLayout.Tab?) {}
        })
    }

    private fun setupRecordsList() {
        waarnemingAdapter = WaarnemingDetailAdapter(
            onRecordClick = { record ->
                if (viewModel.uiState.value.busyMessageResId != null) return@WaarnemingDetailAdapter
                val intent = Intent(this, DatabaseRecordDetailActiviteit::class.java).apply {
                    putExtra("recordid", record.idLocal)
                    putExtra("tellingid", record.tellingid)
                }
                startActivity(intent)
            },
            onDeleteClick = { record ->
                if (viewModel.uiState.value.busyMessageResId != null) return@WaarnemingDetailAdapter
                showDeleteRecordDialog(record)
            },
        )

        val isTablet = resources.configuration.smallestScreenWidthDp >= 600
        binding.rvRecords.apply {
            layoutManager = if (isTablet) {
                GridLayoutManager(this@DatabaseTellingDetailActiviteit, 2)
            } else {
                LinearLayoutManager(this@DatabaseTellingDetailActiviteit)
            }
            adapter = waarnemingAdapter
        }
    }

    private fun setupActions() {
        binding.btnTerug.setOnClickListener { finish() }

        binding.btnOpslaan.setOnClickListener {
            val header = viewModel.uiState.value.header ?: return@setOnClickListener
            val draft = buildHeaderDraft(header)
            viewModel.saveMetadata(draft)
        }

        binding.btnAddRecord.setOnClickListener {
            val tid = currentTellingId ?: return@setOnClickListener
            if (viewModel.uiState.value.isImportLocked) return@setOnClickListener
            val intent = Intent(this, DatabaseRecordDetailActiviteit::class.java).apply {
                putExtra("tellingid", tid)
            }
            startActivity(intent)
        }

        binding.btnHeropenInTelling.setOnClickListener {
            val state = viewModel.uiState.value
            if (state.isImportLocked) return@setOnClickListener
            val header = state.header ?: return@setOnClickListener
            if (hasUnsavedMetadataChanges(header)) {
                showGlassAlertDialog(
                    title = getString(R.string.db_detail_unsaved_sync_title),
                    message = getString(R.string.db_detail_unsaved_reopen_msg),
                    positiveText = getString(R.string.db_detail_unsaved_reopen_save),
                    showCancel = true,
                    onPositive = { viewModel.saveMetadataAndPrepareReopen(buildHeaderDraft(header)) },
                )
            } else {
                viewModel.prepareReopen()
            }
        }

        binding.btnUploadServer.setOnClickListener {
            val state = viewModel.uiState.value
            val header = state.header ?: return@setOnClickListener
            if (hasUnsavedMetadataChanges(header)) {
                showUnsavedSyncDialog(header)
            } else {
                viewModel.uploadToServer()
            }
        }

        binding.etBegintijd.setOnClickListener {
            if (viewModel.uiState.value.isImportLocked) return@setOnClickListener
            DatabaseEditorFormHelper.showDateTimePicker(
                context = this,
                initialEpochSec = selectedBeginEpochSec,
                titleResId = R.string.db_detail_pick_begin_title,
            ) { epochSec ->
                selectedBeginEpochSec = epochSec
                binding.etBegintijd.setText(DatabaseEditorFormHelper.formatEpochDisplay(epochSec.toString()))
            }
        }

        binding.etEindtijd.setOnClickListener {
            if (viewModel.uiState.value.isImportLocked) return@setOnClickListener
            DatabaseEditorFormHelper.showDateTimePicker(
                context = this,
                initialEpochSec = selectedEndEpochSec ?: selectedBeginEpochSec,
                titleResId = R.string.db_detail_pick_end_title,
            ) { epochSec ->
                selectedEndEpochSec = epochSec
                binding.etEindtijd.setText(DatabaseEditorFormHelper.formatEpochDisplay(epochSec.toString()))
            }
        }

        binding.btnClearEindtijd.setOnClickListener {
            if (viewModel.uiState.value.isImportLocked) return@setOnClickListener
            selectedEndEpochSec = null
            binding.etEindtijd.setText("")
        }

        binding.btnToggleExtraMetadata.setOnClickListener {
            extraMetadataExpanded = !extraMetadataExpanded
            binding.layoutExtraMetadata.isVisible = extraMetadataExpanded
            binding.tvToggleExtraMetadataChevron.setText(
                if (extraMetadataExpanded) R.string.db_record_chevron_collapse else R.string.db_record_chevron_expand,
            )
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

    private fun renderUiState(state: TellingDetailUiState) {
        updateProgressDialog(state.busyMessageResId)
        val header = state.header
        if (header == null) {
            if (state.isLoaded && !notFoundHandled && !isFinishing && !isDestroyed) {
                notFoundHandled = true
                Toast.makeText(this, getString(R.string.db_detail_not_found), Toast.LENGTH_SHORT).show()
                finish()
            }
            return
        }

        val isBusy = state.busyMessageResId != null
        binding.tvHeaderTitel.text = "${getString(R.string.db_beheer_telling_details)} #${header.tellingid}"
        binding.cardImportLockBanner.isVisible = state.isImportLocked
        binding.btnAddRecord.isVisible = !state.isImportLocked
        binding.btnAddRecord.isEnabled = !isBusy && !state.isImportLocked
        binding.btnOpslaan.isEnabled = !isBusy && !state.isImportLocked
        binding.btnHeropenInTelling.isVisible = !state.isImportLocked
        binding.btnHeropenInTelling.isEnabled = !isBusy && !state.isImportLocked

        // Records tab & summary
        if (binding.tabLayout.isVisible) {
            binding.tabLayout.getTabAt(0)?.text = getString(R.string.db_detail_tab_records, state.records.size)
        }
        binding.tvRecordsSummary.text = getString(
            R.string.db_detail_records_summary,
            state.records.size,
            state.uniqueSpeciesCount,
            state.totalBirds,
        )
        binding.tvEmptyRecords.isVisible = state.records.isEmpty()
        waarnemingAdapter.submitList(state.records)

        // Read-only system info (always synced with latest Room state)
        binding.tvMetaTellingId.text = getString(R.string.db_detail_sys_tellingid, header.tellingid)
        binding.tvMetaCounts.text = getString(
            R.string.db_detail_sys_counts,
            state.records.size,
            state.uniqueSpeciesCount,
        )
        binding.tvMetaBron.text = getString(R.string.db_detail_sys_bron, header.bron.ifBlank { "-" })
        binding.tvMetaExternTimezone.text = getString(
            R.string.db_detail_sys_extern_tz,
            header.externid.ifBlank { "-" },
            header.timezoneid.ifBlank { "-" },
        )
        binding.tvMetaUuid.text = getString(R.string.db_detail_sys_uuid, header.uuid.ifBlank { "-" })

        updateUploadButtonState(header, state.isImportLocked, isBusy)

        if (!hasPopulatedMetadataForm && state.referenceData.isLoaded) {
            populateMetadataForm(header, state.referenceData)
            hasPopulatedMetadataForm = true
        }
        setMetadataEditable(!state.isImportLocked && !isBusy)
    }

    private fun populateMetadataForm(header: TellingHeader, ref: TellingDetailReferenceData) {
        val blankLabel = getString(R.string.db_detail_option_empty)

        selectedTelpostId = header.telpostid
        DatabaseEditorFormHelper.bindCodeDropdown(
            context = this,
            view = binding.acTelpost,
            options = ref.telpostOptions,
            currentCode = header.telpostid,
            allowBlank = true,
            blankLabel = blankLabel,
        ) { selectedTelpostId = it }

        selectedBeginEpochSec = header.begintijd.trim().toLongOrNull()?.takeIf { it > 0L }
        binding.etBegintijd.setText(DatabaseEditorFormHelper.formatEpochDisplay(header.begintijd))

        selectedEndEpochSec = header.eindtijd.trim().toLongOrNull()?.takeIf { it > 0L }
        binding.etEindtijd.setText(DatabaseEditorFormHelper.formatEpochDisplay(header.eindtijd))

        selectedTypeTelling = header.typetelling
        DatabaseEditorFormHelper.bindCodeDropdown(
            context = this,
            view = binding.acTypeTelling,
            options = ref.typeTellingOptions,
            currentCode = header.typetelling,
            allowBlank = true,
            blankLabel = blankLabel,
        ) { selectedTypeTelling = it }

        selectedStatus = TellingStatus.normalize(header.status)
        DatabaseEditorFormHelper.bindCodeDropdown(
            context = this,
            view = binding.acStatus,
            options = DatabaseTellingDetailViewModel.STATUS_OPTIONS,
            currentCode = selectedStatus,
            allowBlank = false,
            blankLabel = blankLabel,
        ) { selectedStatus = it }

        binding.etOnlineId.setText(header.onlineid)
        binding.etTellers.setText(header.tellers)
        binding.etTellersActief.setText(header.tellersactief)
        binding.etTellersAanwezig.setText(header.tellersaanwezig)

        selectedWindrichting = header.windrichting
        DatabaseEditorFormHelper.bindCodeDropdown(
            context = this,
            view = binding.acWindrichting,
            options = ref.windOptions,
            currentCode = header.windrichting,
            allowBlank = true,
            blankLabel = blankLabel,
        ) { selectedWindrichting = it }

        selectedWindkracht = header.windkracht
        DatabaseEditorFormHelper.bindCodeDropdown(
            context = this,
            view = binding.acWindkracht,
            options = DatabaseTellingDetailViewModel.WIND_FORCE_OPTIONS,
            currentCode = header.windkracht,
            allowBlank = true,
            blankLabel = blankLabel,
        ) { selectedWindkracht = it }

        binding.etTemperatuur.setText(header.temperatuur)

        selectedBewolking = header.bewolking
        DatabaseEditorFormHelper.bindCodeDropdown(
            context = this,
            view = binding.acBewolking,
            options = DatabaseTellingDetailViewModel.CLOUD_OPTIONS,
            currentCode = header.bewolking,
            allowBlank = true,
            blankLabel = blankLabel,
        ) { selectedBewolking = it }

        selectedNeerslag = header.neerslag
        DatabaseEditorFormHelper.bindCodeDropdown(
            context = this,
            view = binding.acNeerslag,
            options = ref.rainOptions,
            currentCode = header.neerslag,
            allowBlank = true,
            blankLabel = blankLabel,
        ) { selectedNeerslag = it }

        binding.etZicht.setText(header.zicht)
        binding.etHpa.setText(header.hpa)
        binding.etWeer.setText(header.weer)
        binding.etOpmerkingen.setText(header.opmerkingen)

        binding.etBewolkingHoogte.setText(header.bewolkinghoogte)
        binding.etDuurNeerslag.setText(header.duurneerslag)
        binding.etMetersNet.setText(header.metersnet)
        binding.etGeluid.setText(header.geluid)
        binding.etHydro.setText(header.hydro)
        binding.etEquipment.setText(header.equipment)
        binding.etUploadTijdstip.setText(header.uploadtijdstip)
    }

    private fun buildHeaderDraft(current: TellingHeader): TellingHeader {
        val ref = viewModel.uiState.value.referenceData
        val blankLabel = getString(R.string.db_detail_option_empty)

        val telpost = DatabaseEditorFormHelper.resolveCodeFromInput(
            binding.acTelpost.text?.toString().orEmpty(),
            ref.telpostOptions,
            blankLabel,
        ).ifBlank { selectedTelpostId }

        val typeTelling = DatabaseEditorFormHelper.resolveCodeFromInput(
            binding.acTypeTelling.text?.toString().orEmpty(),
            ref.typeTellingOptions,
            blankLabel,
        ).ifBlank { selectedTypeTelling }

        val status = DatabaseEditorFormHelper.resolveCodeFromInput(
            binding.acStatus.text?.toString().orEmpty(),
            DatabaseTellingDetailViewModel.STATUS_OPTIONS,
            blankLabel,
        ).ifBlank { selectedStatus }

        val windrichting = DatabaseEditorFormHelper.resolveCodeFromInput(
            binding.acWindrichting.text?.toString().orEmpty(),
            ref.windOptions,
            blankLabel,
        )
        val windkracht = DatabaseEditorFormHelper.resolveCodeFromInput(
            binding.acWindkracht.text?.toString().orEmpty(),
            DatabaseTellingDetailViewModel.WIND_FORCE_OPTIONS,
            blankLabel,
        )
        val bewolking = DatabaseEditorFormHelper.resolveCodeFromInput(
            binding.acBewolking.text?.toString().orEmpty(),
            DatabaseTellingDetailViewModel.CLOUD_OPTIONS,
            blankLabel,
        )
        val neerslag = DatabaseEditorFormHelper.resolveCodeFromInput(
            binding.acNeerslag.text?.toString().orEmpty(),
            ref.rainOptions,
            blankLabel,
        )

        return current.copy(
            onlineid = binding.etOnlineId.text?.toString().orEmpty().trim(),
            telpostid = telpost,
            begintijd = selectedBeginEpochSec?.toString() ?: current.begintijd,
            eindtijd = selectedEndEpochSec?.toString().orEmpty(),
            tellers = binding.etTellers.text?.toString().orEmpty().trim(),
            tellersactief = binding.etTellersActief.text?.toString().orEmpty().trim(),
            tellersaanwezig = binding.etTellersAanwezig.text?.toString().orEmpty().trim(),
            typetelling = typeTelling,
            status = status,
            windrichting = windrichting,
            windkracht = windkracht,
            temperatuur = binding.etTemperatuur.text?.toString().orEmpty().trim(),
            bewolking = bewolking,
            neerslag = neerslag,
            zicht = binding.etZicht.text?.toString().orEmpty().trim(),
            hpa = binding.etHpa.text?.toString().orEmpty().trim(),
            weer = binding.etWeer.text?.toString().orEmpty().trim(),
            opmerkingen = binding.etOpmerkingen.text?.toString().orEmpty().trim(),
            bewolkinghoogte = binding.etBewolkingHoogte.text?.toString().orEmpty().trim(),
            duurneerslag = binding.etDuurNeerslag.text?.toString().orEmpty().trim(),
            metersnet = binding.etMetersNet.text?.toString().orEmpty().trim(),
            geluid = binding.etGeluid.text?.toString().orEmpty().trim(),
            hydro = binding.etHydro.text?.toString().orEmpty().trim(),
            equipment = binding.etEquipment.text?.toString().orEmpty().trim(),
            uploadtijdstip = binding.etUploadTijdstip.text?.toString().orEmpty().trim(),
        )
    }

    private fun setMetadataEditable(enabled: Boolean) {
        binding.tilTelpost.isEnabled = enabled
        binding.acTelpost.isEnabled = enabled
        binding.etBegintijd.isEnabled = enabled
        binding.etEindtijd.isEnabled = enabled
        binding.btnClearEindtijd.isEnabled = enabled
        binding.tilTypeTelling.isEnabled = enabled
        binding.acTypeTelling.isEnabled = enabled
        binding.tilStatus.isEnabled = enabled
        binding.acStatus.isEnabled = enabled
        binding.etOnlineId.isEnabled = enabled
        binding.etTellers.isEnabled = enabled
        binding.etTellersActief.isEnabled = enabled
        binding.etTellersAanwezig.isEnabled = enabled
        binding.tilWindrichting.isEnabled = enabled
        binding.acWindrichting.isEnabled = enabled
        binding.tilWindkracht.isEnabled = enabled
        binding.acWindkracht.isEnabled = enabled
        binding.etTemperatuur.isEnabled = enabled
        binding.tilBewolking.isEnabled = enabled
        binding.acBewolking.isEnabled = enabled
        binding.tilNeerslag.isEnabled = enabled
        binding.acNeerslag.isEnabled = enabled
        binding.etZicht.isEnabled = enabled
        binding.etHpa.isEnabled = enabled
        binding.etWeer.isEnabled = enabled
        binding.etOpmerkingen.isEnabled = enabled
        binding.etBewolkingHoogte.isEnabled = enabled
        binding.etDuurNeerslag.isEnabled = enabled
        binding.etMetersNet.isEnabled = enabled
        binding.etGeluid.isEnabled = enabled
        binding.etHydro.isEnabled = enabled
        binding.etEquipment.isEnabled = enabled
        binding.etUploadTijdstip.isEnabled = enabled
    }

    private fun updateUploadButtonState(header: TellingHeader, blocked: Boolean, isBusy: Boolean) {
        val normalizedStatus = TellingStatus.normalize(header.status)
        when {
            blocked -> {
                binding.btnUploadServer.isEnabled = false
                binding.btnUploadServer.text = getString(R.string.db_telling_upload_blocked_btn)
            }
            normalizedStatus == TellingStatus.UPLOADING -> {
                binding.btnUploadServer.isEnabled = false
                binding.btnUploadServer.text = getString(R.string.db_telling_uploading_btn)
            }
            else -> {
                binding.btnUploadServer.isEnabled = !isBusy
                binding.btnUploadServer.text = getString(R.string.db_telling_detail_sync_button)
            }
        }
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

    private fun handleEvent(event: TellingDetailEvent) {
        if (isFinishing || isDestroyed) return
        when (event) {
            is TellingDetailEvent.ShowToast -> {
                val duration = if (event.isLong) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
                Toast.makeText(this, event.message, duration).show()
            }
            is TellingDetailEvent.ShowDialog -> {
                showGlassAlertDialog(event.title, event.message)
            }
            is TellingDetailEvent.MetadataSaved -> {
                val state = viewModel.uiState.value
                val header = state.header
                if (header != null && state.referenceData.isLoaded) {
                    populateMetadataForm(header, state.referenceData)
                    hasPopulatedMetadataForm = true
                }
            }
            is TellingDetailEvent.ShowActiveConflictDialog -> {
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
                            finish()
                        },
                    )
                } else {
                    showGlassAlertDialog(
                        title = getString(R.string.db_telling_reopen_conflict_title),
                        message = message,
                        positiveText = getString(R.string.db_telling_reopen_conflict_manage_list),
                        showCancel = true,
                        onPositive = { finish() },
                    )
                }
            }
            is TellingDetailEvent.ConfirmMultiUnfinishedReopen -> {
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
                        viewModel.prepareReopen(confirmedMultiUnfinished = true)
                    },
                )
            }
            is TellingDetailEvent.LaunchReopen -> {
                lifecycleScope.launch {
                    RoomTellingReopenLauncher.launch(
                        activity = this@DatabaseTellingDetailActiviteit,
                        header = event.header,
                        records = event.records,
                        finishCurrent = true,
                    )
                }
            }
        }
    }

    private fun hasUnsavedMetadataChanges(current: TellingHeader): Boolean {
        if (!hasPopulatedMetadataForm || viewModel.uiState.value.isImportLocked) return false
        val draft = buildHeaderDraft(current)
        return draft.onlineid.trim() != current.onlineid.trim() ||
            draft.telpostid.trim() != current.telpostid.trim() ||
            draft.begintijd.trim() != current.begintijd.trim() ||
            draft.eindtijd.trim() != current.eindtijd.trim() ||
            draft.tellers.trim() != current.tellers.trim() ||
            draft.tellersactief.trim() != current.tellersactief.trim() ||
            draft.tellersaanwezig.trim() != current.tellersaanwezig.trim() ||
            draft.typetelling.trim() != current.typetelling.trim() ||
            TellingStatus.normalize(draft.status) != TellingStatus.normalize(current.status) ||
            draft.windrichting.trim() != current.windrichting.trim() ||
            draft.windkracht.trim() != current.windkracht.trim() ||
            draft.temperatuur.trim() != current.temperatuur.trim() ||
            draft.bewolking.trim() != current.bewolking.trim() ||
            draft.neerslag.trim() != current.neerslag.trim() ||
            draft.zicht.trim() != current.zicht.trim() ||
            draft.hpa.trim() != current.hpa.trim() ||
            draft.weer.trim() != current.weer.trim() ||
            draft.opmerkingen.trim() != current.opmerkingen.trim() ||
            draft.bewolkinghoogte.trim() != current.bewolkinghoogte.trim() ||
            draft.duurneerslag.trim() != current.duurneerslag.trim() ||
            draft.metersnet.trim() != current.metersnet.trim() ||
            draft.geluid.trim() != current.geluid.trim() ||
            draft.hydro.trim() != current.hydro.trim() ||
            draft.equipment.trim() != current.equipment.trim() ||
            draft.uploadtijdstip.trim() != current.uploadtijdstip.trim()
    }

    private fun showUnsavedSyncDialog(header: TellingHeader) {
        if (isFinishing || isDestroyed) return
        val dialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.db_detail_unsaved_sync_title))
            .setMessage(getString(R.string.db_detail_unsaved_sync_msg))
            .setPositiveButton(getString(R.string.db_detail_unsaved_sync_save_and_sync)) { _, _ ->
                viewModel.saveMetadataAndUpload(buildHeaderDraft(header))
            }
            .setNeutralButton(getString(R.string.db_detail_unsaved_sync_only_saved)) { _, _ ->
                viewModel.uploadToServer()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog.show()
        DialogStyler.apply(dialog)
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

    private fun showDeleteRecordDialog(record: Waarneming) {
        val ref = viewModel.uiState.value.referenceData
        val speciesName = ref.speciesNameById[record.soortid.trim()] ?: record.soortid
        val timeText = DatabaseEditorFormHelper.formatTimeOnly(record.tijdstip)
            .ifBlank { "#${record.idLocal}" }

        showGlassAlertDialog(
            title = getString(R.string.db_detail_delete_record_title),
            message = getString(R.string.db_detail_delete_record_msg, speciesName, timeText),
            positiveText = getString(R.string.db_record_btn_delete),
            showCancel = true,
            onPositive = { viewModel.deleteRecord(record) },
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
