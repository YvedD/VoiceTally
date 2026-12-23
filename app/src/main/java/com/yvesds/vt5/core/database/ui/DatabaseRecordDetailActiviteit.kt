package com.yvesds.vt5.core.database.ui

import android.app.Dialog
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.yvesds.vt5.R
import com.yvesds.vt5.core.database.entities.Waarneming
import com.yvesds.vt5.core.ui.DialogStyler
import com.yvesds.vt5.core.ui.ProgressDialogHelper
import com.yvesds.vt5.databinding.SchermDbRecordDetailBinding
import com.yvesds.vt5.features.serverdata.model.SpeciesItem
import kotlinx.coroutines.launch

class DatabaseRecordDetailActiviteit : AppCompatActivity() {

    private lateinit var binding: SchermDbRecordDetailBinding
    private lateinit var viewModel: DatabaseRecordDetailViewModel

    private var progressDialog: Dialog? = null
    private var hasPopulatedForm = false
    private var notFoundHandled = false
    private var extraSectionExpanded = false

    private var selectedSoortId: String? = null
    private var selectedTimestampEpochSec: Long? = null
    private var currentAllSpecies: List<SpeciesItem> = emptyList()

    private val totalCountWatcher = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: Editable?) {
            updateLiveTotalBadge()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = SchermDbRecordDetailBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val tellingId = intent.getStringExtra("tellingid")?.trim().orEmpty()
        val recordId = intent.getStringExtra("recordid")?.trim()?.takeIf { it.isNotEmpty() }
        if (tellingId.isEmpty()) {
            Toast.makeText(this, getString(R.string.db_detail_not_found), Toast.LENGTH_SHORT).show()
            finish()
            return
        }

        viewModel = ViewModelProvider(this)[DatabaseRecordDetailViewModel::class.java]
        viewModel.load(tellingId, recordId)

        setupListeners()
        observeViewModel()
    }

    override fun onDestroy() {
        ProgressDialogHelper.dismissSafely(progressDialog)
        progressDialog = null
        super.onDestroy()
    }

    private fun setupListeners() {
        binding.btnTerug.setOnClickListener { finish() }

        binding.btnOpslaan.setOnClickListener {
            saveRecord()
        }

        binding.btnVerwijderRecord.setOnClickListener {
            confirmDeleteRecord()
        }

        binding.etAantal.addTextChangedListener(totalCountWatcher)
        binding.etAantalTerug.addTextChangedListener(totalCountWatcher)
        binding.etLokaal.addTextChangedListener(totalCountWatcher)

        binding.etTijdstip.setOnClickListener {
            if (viewModel.uiState.value.isImportLocked) return@setOnClickListener
            DatabaseEditorFormHelper.showDateTimePicker(
                context = this,
                initialEpochSec = selectedTimestampEpochSec,
                titleResId = R.string.db_record_pick_time_title,
            ) { epochSec ->
                selectedTimestampEpochSec = epochSec
                binding.etTijdstip.setText(DatabaseEditorFormHelper.formatEpochDisplay(epochSec.toString()))
            }
        }

        binding.btnToggleExtraRecord.setOnClickListener {
            extraSectionExpanded = !extraSectionExpanded
            binding.layoutExtraRecord.isVisible = extraSectionExpanded
            binding.tvToggleExtraRecordChevron.setText(
                if (extraSectionExpanded) R.string.db_record_chevron_collapse else R.string.db_record_chevron_expand,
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

    private fun renderUiState(state: RecordDetailUiState) {
        updateProgressDialog(state.busyMessageResId)
        if (!state.isLoaded) return

        if (state.notFound) {
            if (!notFoundHandled && !isFinishing && !isDestroyed) {
                notFoundHandled = true
                Toast.makeText(
                    this,
                    getString(if (state.header == null) R.string.db_detail_not_found else R.string.db_record_not_found),
                    Toast.LENGTH_SHORT,
                ).show()
                finish()
            }
            return
        }

        val initial = state.initialRecord ?: return
        val isBusy = state.busyMessageResId != null

        binding.tvHeaderTitel.setText(
            if (state.isNewMode) R.string.db_record_title_add else R.string.db_beheer_record_bewerken,
        )
        binding.cardRecordLockBanner.isVisible = state.isImportLocked
        binding.btnVerwijderRecord.isVisible = !state.isNewMode && !state.isImportLocked
        binding.btnVerwijderRecord.isEnabled = !isBusy && !state.isImportLocked
        binding.btnOpslaan.isEnabled = !isBusy && !state.isImportLocked

        if (!hasPopulatedForm) {
            populateForm(state, initial)
            hasPopulatedForm = true
        }
        setFormEditable(!state.isImportLocked && !isBusy)
    }

    private fun populateForm(state: RecordDetailUiState, record: Waarneming) {
        currentAllSpecies = state.allSpecies
        val blankLabel = getString(R.string.db_detail_option_empty)

        // Searchable species selector
        val speciesNames = currentAllSpecies.map { it.soortnaam }
        val speciesAdapter = ArrayAdapter(this, R.layout.item_vt5_glass_dropdown, speciesNames)
        binding.acSoort.setDropDownBackgroundResource(R.drawable.bg_vt5_glass_dropdown)
        binding.acSoort.setAdapter(speciesAdapter)
        binding.acSoort.setOnItemClickListener { _, _, position, _ ->
            val pickedName = speciesAdapter.getItem(position).orEmpty()
            selectedSoortId = currentAllSpecies.firstOrNull { it.soortnaam == pickedName }?.soortid
            binding.tilSoort.error = null
        }

        selectedSoortId = record.soortid.trim().takeIf { it.isNotEmpty() }
        val initialSpeciesLabel = selectedSoortId?.let { sid ->
            currentAllSpecies.firstOrNull { it.soortid == sid }?.soortnaam ?: sid
        }.orEmpty()
        binding.acSoort.setText(initialSpeciesLabel, false)

        // Core counts & timestamp & remarks
        binding.etAantal.setText(record.aantal)
        binding.etAantalTerug.setText(record.aantalterug)
        binding.etLokaal.setText(record.lokaal)
        updateLiveTotalBadge()

        selectedTimestampEpochSec = record.tijdstip.trim().toLongOrNull()?.takeIf { it > 0L }
        binding.etTijdstip.setText(DatabaseEditorFormHelper.formatEpochDisplay(record.tijdstip))
        binding.etOpmerkingen.setText(record.opmerkingen)

        // Directions & annotations
        DatabaseEditorFormHelper.bindCodeDropdown(
            context = this,
            view = binding.acRichting,
            options = DatabaseEditorFormHelper.COMPASS_DIRECTIONS,
            currentCode = record.richting,
            blankLabel = blankLabel,
        ) {}
        DatabaseEditorFormHelper.bindCodeDropdown(
            context = this,
            view = binding.acRichtingTerug,
            options = DatabaseEditorFormHelper.COMPASS_DIRECTIONS,
            currentCode = record.richtingterug,
            blankLabel = blankLabel,
        ) {}
        DatabaseEditorFormHelper.bindCodeDropdown(
            context = this,
            view = binding.acSightingDirection,
            options = DatabaseEditorFormHelper.COMPASS_DIRECTIONS,
            currentCode = record.sightingdirection,
            blankLabel = blankLabel,
        ) {}
        DatabaseEditorFormHelper.bindCodeDropdown(
            context = this,
            view = binding.acGeslacht,
            options = state.geslachtOptions,
            currentCode = record.geslacht,
            blankLabel = blankLabel,
        ) {}
        DatabaseEditorFormHelper.bindCodeDropdown(
            context = this,
            view = binding.acLeeftijd,
            options = state.leeftijdOptions,
            currentCode = record.leeftijd,
            blankLabel = blankLabel,
        ) {}
        DatabaseEditorFormHelper.bindCodeDropdown(
            context = this,
            view = binding.acKleed,
            options = state.kleedOptions,
            currentCode = record.kleed,
            blankLabel = blankLabel,
        ) {}
        DatabaseEditorFormHelper.bindCodeDropdown(
            context = this,
            view = binding.acLocation,
            options = state.locationOptions,
            currentCode = record.location,
            blankLabel = blankLabel,
        ) {}
        DatabaseEditorFormHelper.bindCodeDropdown(
            context = this,
            view = binding.acHeight,
            options = state.heightOptions,
            currentCode = record.height,
            blankLabel = blankLabel,
        ) {}

        // Extra server fields
        binding.etAantalPlus.setText(record.aantal_plus)
        binding.etAantalTerugPlus.setText(record.aantalterug_plus)
        binding.etLokaalPlus.setText(record.lokaal_plus)
        binding.cbMarkeren.isChecked = isFlagChecked(record.markeren)
        binding.cbMarkerenLokaal.isChecked = isFlagChecked(record.markerenlokaal)
        binding.etTrektype.setText(record.trektype)
        binding.etTeltype.setText(record.teltype)
        binding.etGroupId.setText(record.groupid)
        binding.etUploadTijdstip.setText(record.uploadtijdstip)

        binding.tvRecordSystemInfo.text = getString(
            R.string.db_record_system_info,
            record.idLocal.ifBlank { "-" },
            record.tellingid.ifBlank { "-" },
            record.onlineid.ifBlank { "-" },
        )
    }

    private fun saveRecord() {
        val state = viewModel.uiState.value
        val baseRecord = state.initialRecord ?: return
        val blankLabel = getString(R.string.db_detail_option_empty)

        val rawSpeciesText = binding.acSoort.text?.toString()?.trim().orEmpty()
        val resolvedSoortId = resolveSoortId(rawSpeciesText, baseRecord.soortid)
        if (resolvedSoortId.isNullOrBlank()) {
            binding.tilSoort.error = getString(R.string.db_record_species_invalid)
            return
        }
        binding.tilSoort.error = null

        val aantal = binding.etAantal.text?.toString().orEmpty().trim().ifBlank { "0" }
        val aantalTerug = binding.etAantalTerug.text?.toString().orEmpty().trim().ifBlank { "0" }
        val lokaal = binding.etLokaal.text?.toString().orEmpty().trim().ifBlank { "0" }
        val total = (
            (aantal.toIntOrNull() ?: 0) +
                (aantalTerug.toIntOrNull() ?: 0) +
                (lokaal.toIntOrNull() ?: 0)
            ).toString()

        val draft = baseRecord.copy(
            soortid = resolvedSoortId,
            aantal = aantal,
            aantalterug = aantalTerug,
            lokaal = lokaal,
            totaalaantal = total,
            tijdstip = selectedTimestampEpochSec?.toString() ?: baseRecord.tijdstip,
            opmerkingen = binding.etOpmerkingen.text?.toString().orEmpty().trim(),
            richting = DatabaseEditorFormHelper.resolveCodeFromInput(
                binding.acRichting.text?.toString().orEmpty(),
                DatabaseEditorFormHelper.COMPASS_DIRECTIONS,
                blankLabel,
            ),
            richtingterug = DatabaseEditorFormHelper.resolveCodeFromInput(
                binding.acRichtingTerug.text?.toString().orEmpty(),
                DatabaseEditorFormHelper.COMPASS_DIRECTIONS,
                blankLabel,
            ),
            sightingdirection = DatabaseEditorFormHelper.resolveCodeFromInput(
                binding.acSightingDirection.text?.toString().orEmpty(),
                DatabaseEditorFormHelper.COMPASS_DIRECTIONS,
                blankLabel,
            ),
            geslacht = DatabaseEditorFormHelper.resolveCodeFromInput(
                binding.acGeslacht.text?.toString().orEmpty(),
                state.geslachtOptions,
                blankLabel,
            ),
            leeftijd = DatabaseEditorFormHelper.resolveCodeFromInput(
                binding.acLeeftijd.text?.toString().orEmpty(),
                state.leeftijdOptions,
                blankLabel,
            ),
            kleed = DatabaseEditorFormHelper.resolveCodeFromInput(
                binding.acKleed.text?.toString().orEmpty(),
                state.kleedOptions,
                blankLabel,
            ),
            location = DatabaseEditorFormHelper.resolveCodeFromInput(
                binding.acLocation.text?.toString().orEmpty(),
                state.locationOptions,
                blankLabel,
            ),
            height = DatabaseEditorFormHelper.resolveCodeFromInput(
                binding.acHeight.text?.toString().orEmpty(),
                state.heightOptions,
                blankLabel,
            ),
            aantal_plus = binding.etAantalPlus.text?.toString().orEmpty().trim().ifBlank { "0" },
            aantalterug_plus = binding.etAantalTerugPlus.text?.toString().orEmpty().trim().ifBlank { "0" },
            lokaal_plus = binding.etLokaalPlus.text?.toString().orEmpty().trim().ifBlank { "0" },
            markeren = if (binding.cbMarkeren.isChecked) "1" else "0",
            markerenlokaal = if (binding.cbMarkerenLokaal.isChecked) "1" else "0",
            trektype = binding.etTrektype.text?.toString().orEmpty().trim(),
            teltype = binding.etTeltype.text?.toString().orEmpty().trim(),
            groupid = binding.etGroupId.text?.toString().orEmpty().trim(),
            uploadtijdstip = binding.etUploadTijdstip.text?.toString().orEmpty().trim(),
        )

        viewModel.saveRecord(draft)
    }

    private fun resolveSoortId(rawInput: String, fallbackExistingId: String): String? {
        if (rawInput.isEmpty()) return null
        if (currentAllSpecies.isEmpty()) {
            return selectedSoortId ?: fallbackExistingId.takeIf { it.isNotBlank() }
        }
        val byExactName = currentAllSpecies.firstOrNull {
            it.soortnaam.equals(rawInput, ignoreCase = true)
        }?.soortid
        if (byExactName != null) return byExactName

        val byId = currentAllSpecies.firstOrNull {
            it.soortid.equals(rawInput, ignoreCase = true)
        }?.soortid
        if (byId != null) return byId

        // Preserve existing unknown/legacy species ID only if input wasn't edited to an invalid string
        if (fallbackExistingId.isNotBlank() && rawInput == fallbackExistingId) {
            return fallbackExistingId
        }
        return null
    }

    private fun updateLiveTotalBadge() {
        val main = binding.etAantal.text?.toString()?.trim()?.toIntOrNull() ?: 0
        val ret = binding.etAantalTerug.text?.toString()?.trim()?.toIntOrNull() ?: 0
        val loc = binding.etLokaal.text?.toString()?.trim()?.toIntOrNull() ?: 0
        binding.tvTotaalAantalBadge.text = getString(R.string.db_record_total_badge, main + ret + loc)
    }

    private fun setFormEditable(enabled: Boolean) {
        binding.tilSoort.isEnabled = enabled
        binding.acSoort.isEnabled = enabled
        binding.etAantal.isEnabled = enabled
        binding.etAantalTerug.isEnabled = enabled
        binding.etLokaal.isEnabled = enabled
        binding.etTijdstip.isEnabled = enabled
        binding.etOpmerkingen.isEnabled = enabled
        binding.tilRichting.isEnabled = enabled
        binding.acRichting.isEnabled = enabled
        binding.tilRichtingTerug.isEnabled = enabled
        binding.acRichtingTerug.isEnabled = enabled
        binding.tilSightingDirection.isEnabled = enabled
        binding.acSightingDirection.isEnabled = enabled
        binding.tilGeslacht.isEnabled = enabled
        binding.acGeslacht.isEnabled = enabled
        binding.tilLeeftijd.isEnabled = enabled
        binding.acLeeftijd.isEnabled = enabled
        binding.tilKleed.isEnabled = enabled
        binding.acKleed.isEnabled = enabled
        binding.tilLocation.isEnabled = enabled
        binding.acLocation.isEnabled = enabled
        binding.tilHeight.isEnabled = enabled
        binding.acHeight.isEnabled = enabled
        binding.etAantalPlus.isEnabled = enabled
        binding.etAantalTerugPlus.isEnabled = enabled
        binding.etLokaalPlus.isEnabled = enabled
        binding.cbMarkeren.isEnabled = enabled
        binding.cbMarkerenLokaal.isEnabled = enabled
        binding.etTrektype.isEnabled = enabled
        binding.etTeltype.isEnabled = enabled
        binding.etGroupId.isEnabled = enabled
        binding.etUploadTijdstip.isEnabled = enabled
    }

    private fun isFlagChecked(raw: String): Boolean {
        return raw.trim().equals("1", ignoreCase = true) || raw.trim().equals("true", ignoreCase = true)
    }

    private fun confirmDeleteRecord() {
        val state = viewModel.uiState.value
        val record = state.initialRecord ?: return
        val speciesName = currentAllSpecies.firstOrNull { it.soortid == record.soortid }?.soortnaam
            ?: record.soortid
        val timeText = DatabaseEditorFormHelper.formatTimeOnly(record.tijdstip)
            .ifBlank { "#${record.idLocal}" }

        showGlassAlertDialog(
            title = getString(R.string.db_detail_delete_record_title),
            message = getString(R.string.db_detail_delete_record_msg, speciesName, timeText),
            positiveText = getString(R.string.db_record_btn_delete),
            showCancel = true,
            onPositive = { viewModel.deleteRecord() },
        )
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

    private fun handleEvent(event: RecordDetailEvent) {
        if (isFinishing || isDestroyed) return
        when (event) {
            is RecordDetailEvent.ShowDialog -> {
                showGlassAlertDialog(event.title, event.message)
            }
            is RecordDetailEvent.SavedAndFinish -> {
                Toast.makeText(this, event.message, Toast.LENGTH_SHORT).show()
                finish()
            }
            is RecordDetailEvent.DeletedAndFinish -> {
                Toast.makeText(this, getString(R.string.db_detail_delete_record_done), Toast.LENGTH_SHORT).show()
                finish()
            }
        }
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
