package com.yvesds.vt5.features.telling

import android.annotation.SuppressLint
import android.app.DatePickerDialog
import android.app.Dialog
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.ArrayAdapter
import android.widget.AutoCompleteTextView
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.NumberPicker
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.edit
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputEditText
import com.yvesds.vt5.R
import com.yvesds.vt5.core.database.VoiceTallyDatabase
import com.yvesds.vt5.core.database.toServerItem
import com.yvesds.vt5.core.opslag.SaFStorageHelper
import com.yvesds.vt5.core.database.repository.HybridTellingRepository
import com.yvesds.vt5.core.ui.CompassNeedleView
import com.yvesds.vt5.core.ui.DialogStyler
import com.yvesds.vt5.core.ui.PopupThemeHelper
import com.yvesds.vt5.features.annotation.AnnotationsManager
import com.yvesds.vt5.features.serverdata.model.CodeItemSlim
import com.yvesds.vt5.features.serverdata.model.DataSnapshot
import com.yvesds.vt5.features.serverdata.model.ServerDataCache
import com.yvesds.vt5.net.ServerTellingDataItem
import com.yvesds.vt5.net.ServerTellingEnvelope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * TellingBeheerScherm: Activity voor het beheren van opgeslagen tellingen.
 *
 * Biedt een UI voor:
 * - Lijst van opgeslagen tellingen bekijken
 * - Telling selecteren en details bekijken
 * - Records bewerken, toevoegen, verwijderen
 * - Metadata bewerken
 * - Telling verwijderen
 * - Opslaan en uploaden naar server
 */
class TellingBeheerScherm : AppCompatActivity() {

    companion object {
        private const val TAG = "TellingBeheerScherm"
        private const val PREFS_UPLOADS = "vt5_uploads"
        private const val KEY_PENDING_UPLOADS = "pending_uploads"
    }

    private lateinit var toolset: TellingBeheerToolset
    private lateinit var safHelper: SaFStorageHelper
    private val hybridRepository by lazy { HybridTellingRepository(this) }

    // Views
    private lateinit var tvTitel: TextView
    private lateinit var btnTerug: MaterialButton
    private lateinit var layoutList: View
    private lateinit var layoutDetail: View
    private lateinit var tvLoading: TextView
    private lateinit var tvEmpty: TextView
    private lateinit var rvTellingen: RecyclerView

    // Detail views
    private lateinit var tvDetailFilename: TextView
    private lateinit var tvDetailInfo: TextView
    private lateinit var tvDetailTelpost: TextView
    private lateinit var btnHeropenenTelling: MaterialButton
    private lateinit var btnMetadataBewerken: MaterialButton
    private lateinit var btnRecordToevoegen: MaterialButton
    private lateinit var btnOpslaan: MaterialButton
    private lateinit var btnTellingVerwijderen: MaterialButton
    private lateinit var rvRecords: RecyclerView
    private lateinit var btnSelectUnsent: MaterialButton
    private lateinit var btnUploadSelected: MaterialButton
    private lateinit var btnDeleteSelected: MaterialButton

    // State
    private var tellingenList: List<TellingFileInfo> = emptyList()
    private var currentFilename: String? = null
    private var currentEnvelope: ServerTellingEnvelope? = null
    private var hasUnsavedChanges = false

    // Adapters
    private lateinit var tellingenAdapter: TellingenAdapter
    private lateinit var recordsAdapter: RecordsAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.scherm_telling_beheer)

        safHelper = SaFStorageHelper(this)
        toolset = TellingBeheerToolset(this, safHelper)

        setupBackPressedCallback()
        initViews()
        setupListeners()
        loadTellingenList()
    }

    /**
     * Setup OnBackPressedCallback voor moderne back button handling.
     * Vervangt deprecated onBackPressed() override.
     */
    private fun setupBackPressedCallback() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (layoutDetail.isVisible) {
                    if (hasUnsavedChanges) {
                        showUnsavedChangesDialog()
                    } else {
                        showListView()
                    }
                } else {
                    // Disable this callback and let the system handle the back press
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    private fun initViews() {
        tvTitel = findViewById(R.id.tvTitel)
        btnTerug = findViewById(R.id.btnTerug)
        layoutList = findViewById(R.id.layoutList)
        layoutDetail = findViewById(R.id.layoutDetail)
        tvLoading = findViewById(R.id.tvLoading)
        tvEmpty = findViewById(R.id.tvEmpty)
        rvTellingen = findViewById(R.id.rvTellingen)

        tvDetailFilename = findViewById(R.id.tvDetailFilename)
        tvDetailInfo = findViewById(R.id.tvDetailInfo)
        tvDetailTelpost = findViewById(R.id.tvDetailTelpost)
        btnHeropenenTelling = findViewById(R.id.btnHeropenenTelling)
        btnMetadataBewerken = findViewById(R.id.btnMetadataBewerken)
        btnRecordToevoegen = findViewById(R.id.btnRecordToevoegen)
        btnOpslaan = findViewById(R.id.btnOpslaan)
        btnTellingVerwijderen = findViewById(R.id.btnTellingVerwijderen)
        rvRecords = findViewById(R.id.rvRecords)
        btnSelectUnsent = findViewById(R.id.btnSelectUnsent)
        btnUploadSelected = findViewById(R.id.btnUploadSelected)
        btnDeleteSelected = findViewById(R.id.btnDeleteSelected)

        // Setup RecyclerViews
        tellingenAdapter = TellingenAdapter(
            onClick = { info -> onTellingSelected(info) },
            onSelectionChanged = { updateActionButtonsState() }
        )
        rvTellingen.layoutManager = LinearLayoutManager(this)
        rvTellingen.adapter = tellingenAdapter

        recordsAdapter = RecordsAdapter(
            onEdit = { index, item -> showEditRecordDialog(index, item) },
            onDelete = { index, item -> showDeleteRecordDialog(index, item) }
        )
        rvRecords.layoutManager = LinearLayoutManager(this)
        rvRecords.adapter = recordsAdapter
    }

    private fun setupListeners() {
        btnTerug.setOnClickListener {
            if (layoutDetail.isVisible) {
                if (hasUnsavedChanges) {
                    showUnsavedChangesDialog()
                } else {
                    showListView()
                }
            } else {
                finish()
            }
        }

        btnSelectUnsent.setOnClickListener {
            selectUnsentTellingen()
        }

        btnUploadSelected.setOnClickListener {
            performBatchUpload()
        }

        btnHeropenenTelling.setOnClickListener {
            val fileInfo = tellingenList.find { it.filename == currentFilename }
            val env = currentEnvelope
            if (fileInfo != null && env != null) {
                reopenTelling(fileInfo, env)
            }
        }

        btnMetadataBewerken.setOnClickListener {
            currentEnvelope?.let { showEditMetadataDialog(it) }
        }

        btnRecordToevoegen.setOnClickListener {
            showAddRecordDialog()
        }

        btnOpslaan.setOnClickListener {
            saveCurrentTelling()
        }

        btnTellingVerwijderen.setOnClickListener {
            currentFilename?.let { showDeleteTellingDialog(it) }
        }

        btnDeleteSelected.setOnClickListener {
            val selected = tellingenAdapter.getSelectedFilenames()
            if (selected.isNotEmpty()) {
                showDeleteMultipleTellingenDialog(selected)
            }
        }
    }

    private fun loadTellingenList() {
        tvLoading.visibility = View.VISIBLE
        tvEmpty.visibility = View.GONE
        rvTellingen.visibility = View.GONE

        lifecycleScope.launch {
            try {
                tellingenList = withContext(Dispatchers.IO) {
                    toolset.listSavedTellingen()
                }

                tvLoading.visibility = View.GONE

                if (tellingenList.isEmpty()) {
                    tvEmpty.visibility = View.VISIBLE
                    rvTellingen.visibility = View.GONE
                } else {
                    tvEmpty.visibility = View.GONE
                    rvTellingen.visibility = View.VISIBLE
                    tellingenAdapter.submitList(tellingenList)
                }
            } catch (e: Exception) {
                tvLoading.visibility = View.GONE
                tvEmpty.visibility = View.VISIBLE
                tvEmpty.text = getString(R.string.beheer_laden_fout, e.message ?: "")
            }
        }
    }

    private fun onTellingSelected(info: TellingFileInfo) {
        lifecycleScope.launch {
            try {
                val envelope = withContext(Dispatchers.IO) {
                    toolset.loadTelling(info.filename)
                }

                if (envelope != null) {
                    currentFilename = info.filename
                    currentEnvelope = envelope
                    hasUnsavedChanges = false
                    showDetailView(info, envelope)
                } else {
                    Toast.makeText(this@TellingBeheerScherm, getString(R.string.beheer_telling_kon_niet_laden), Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                Toast.makeText(this@TellingBeheerScherm, getString(R.string.beheer_fout, e.message ?: ""), Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun showListView() {
        tvTitel.text = getString(R.string.beheer_titel)
        layoutList.visibility = View.VISIBLE
        layoutDetail.visibility = View.GONE
        currentFilename = null
        currentEnvelope = null
        hasUnsavedChanges = false
        loadTellingenList()
    }

    private fun showDetailView(info: TellingFileInfo, envelope: ServerTellingEnvelope) {
        tvTitel.text = getString(R.string.beheer_terug)
        layoutList.visibility = View.GONE
        layoutDetail.visibility = View.VISIBLE

        tvDetailFilename.text = info.filename
        tvDetailInfo.text = getString(R.string.beheer_telling_info, envelope.data.size,
            envelope.data.map { it.soortid }.toSet().size)
        tvDetailTelpost.text = getString(
            R.string.beheer_detail_telpost_tellers,
            envelope.telpostid,
            envelope.tellers
        )

        updateRecordsList(envelope)
    }

    private fun updateRecordsList(envelope: ServerTellingEnvelope) {
        recordsAdapter.submitList(envelope.data.mapIndexed { index, item -> index to item })
        // Force RecyclerView to recalculate layout after data change
        // This is needed because rvRecords is inside a ScrollView with wrap_content height
        rvRecords.requestLayout()
    }

    private fun showEditMetadataDialog(envelope: ServerTellingEnvelope) {
        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(R.layout.dialog_edit_metadata)
        dialog.setCancelable(true)
        dialog.window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)

        val tvTitle = dialog.findViewById<TextView>(R.id.tvTitle)
        val onlineIdLabel = envelope.onlineid.takeIf { it.isNotBlank() } ?: "-"
        tvTitle?.text = getString(R.string.meta_titel_basis_with_id, onlineIdLabel)

        val acTelpost = dialog.findViewById<AutoCompleteTextView>(R.id.acTelpost)
        val etDatum = dialog.findViewById<TextInputEditText>(R.id.etDatum)
        val etTijd = dialog.findViewById<TextInputEditText>(R.id.etTijd)
        val etTellers = dialog.findViewById<TextInputEditText>(R.id.etTellers)
        val etWeerOpmerking = dialog.findViewById<TextInputEditText>(R.id.etWeerOpmerking)
        val acWindrichting = dialog.findViewById<AutoCompleteTextView>(R.id.acWindrichting)
        val etTemperatuur = dialog.findViewById<TextInputEditText>(R.id.etTemperatuur)
        val acBewolking = dialog.findViewById<AutoCompleteTextView>(R.id.acBewolking)
        val etZicht = dialog.findViewById<TextInputEditText>(R.id.etZicht)
        val acWindkracht = dialog.findViewById<AutoCompleteTextView>(R.id.acWindkracht)
        val acNeerslag = dialog.findViewById<AutoCompleteTextView>(R.id.acNeerslag)
        val etLuchtdruk = dialog.findViewById<TextInputEditText>(R.id.etLuchtdruk)
        val acTypeTelling = dialog.findViewById<AutoCompleteTextView>(R.id.acTypeTelling)
        val etOpmerkingen = dialog.findViewById<TextInputEditText>(R.id.etOpmerkingen)
        val btnAnnuleer = dialog.findViewById<MaterialButton>(R.id.btnAnnuleer)
        val btnOk = dialog.findViewById<MaterialButton>(R.id.btnVerder)

        btnOk.text = getString(R.string.dlg_ok)

        val dateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
        val timeFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
        val dateTimeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())

        var selectedTelpostId = envelope.telpostid
        var selectedBegintijdEpoch = envelope.begintijd.toLongOrNull() ?: 0L
        var selectedWindrichting: String? = null
        var selectedBewolking: String? = null
        var selectedWindkracht: String? = null
        var selectedNeerslag: String? = null
        var selectedTypeTelling: String? = null

        fun parseEpoch(dateStr: String, timeStr: String, fallback: Long): Long {
            return try {
                dateTimeFormat.parse("$dateStr $timeStr")?.time?.div(1000) ?: fallback
            } catch (_: Exception) {
                fallback
            }
        }

        fun setDateTimeFromEpoch(epoch: Long) {
            if (epoch > 0) {
                val date = Date(epoch * 1000)
                etDatum.setText(dateFormat.format(date))
                etTijd.setText(timeFormat.format(date))
            }
        }

        fun windkrachtValueFromDisplay(display: String): String {
            return when {
                display.equals("<1bf", ignoreCase = true) -> "0"
                display.endsWith("bf", ignoreCase = true) -> display.dropLast(2).trim()
                else -> display.trim()
            }
        }

        fun bewolkingValueFromDisplay(display: String): String {
            return display.substringBefore("/").trim()
        }

        fun findMatchingLabel(value: String, items: List<CodeItemSlim>): String? {
            if (value.isBlank()) return null
            return items.firstOrNull { it.value == value }?.text
                ?: items.firstOrNull { it.text.equals(value, ignoreCase = true) }?.text
        }

        fun changedOrNull(newValue: String, oldValue: String): String? {
            return if (newValue == oldValue) null else newValue
        }

        setDateTimeFromEpoch(selectedBegintijdEpoch)
        etTellers.setText(envelope.tellers)
        etWeerOpmerking.setText(envelope.weer)
        etTemperatuur.setText(envelope.temperatuur)
        etZicht.setText(envelope.zicht)
        etLuchtdruk.setText(envelope.hpa)
        etOpmerkingen.setText(envelope.opmerkingen)

        etDatum.setOnClickListener {
            val cal = Calendar.getInstance()
            if (selectedBegintijdEpoch > 0) {
                cal.timeInMillis = selectedBegintijdEpoch * 1000
            }
            DatePickerDialog(
                this,
                { _, year, month, dayOfMonth ->
                    val mm = (month + 1).toString().padStart(2, '0')
                    val dd = dayOfMonth.toString().padStart(2, '0')
                    val dateStr = "$year-$mm-$dd"
                    etDatum.setText(dateStr)
                    val timeStr = etTijd.text?.toString()?.trim().orEmpty().ifBlank { "00:00" }
                    selectedBegintijdEpoch = parseEpoch(dateStr, timeStr, selectedBegintijdEpoch)
                },
                cal.get(Calendar.YEAR),
                cal.get(Calendar.MONTH),
                cal.get(Calendar.DAY_OF_MONTH)
            ).show()
        }

        etTijd.setOnClickListener {
            showTimePickerDialog(etTijd, selectedBegintijdEpoch) { newEpoch ->
                selectedBegintijdEpoch = newEpoch
            }
        }

        lifecycleScope.launch {
            val snapshot = try {
                withContext(Dispatchers.IO) { ServerDataCache.getOrLoad(this@TellingBeheerScherm) }
            } catch (_: Exception) {
                null
            }
            if (snapshot == null) {
                acTelpost.setText(envelope.telpostid)
                return@launch
            }

            val sites = snapshot.sitesById.values
                .sortedBy { it.telpostnaam.lowercase(Locale.getDefault()) }
            val siteLabels = sites.map { it.telpostnaam }
            val siteIds = sites.map { it.telpostid }
            acTelpost.setAdapter(ArrayAdapter(this@TellingBeheerScherm, android.R.layout.simple_list_item_1, siteLabels))
            val currentSiteIdx = siteIds.indexOf(envelope.telpostid)
            if (currentSiteIdx >= 0) {
                acTelpost.setText(siteLabels[currentSiteIdx], false)
            }
            acTelpost.setOnItemClickListener { _, _, pos, _ ->
                selectedTelpostId = siteIds[pos]
            }

            val windCodes = snapshot.codesByCategory["wind"].orEmpty()
            val windLabels = windCodes.map { it.text }
            val windValuesByLabel = windCodes.associate { it.text to it.value }
            acWindrichting.setAdapter(ArrayAdapter(this@TellingBeheerScherm, android.R.layout.simple_list_item_1, windLabels))
            findMatchingLabel(envelope.windrichting, windCodes)?.let { label ->
                acWindrichting.setText(label, false)
                selectedWindrichting = windValuesByLabel[label] ?: envelope.windrichting
            }
            acWindrichting.setOnItemClickListener { _, _, pos, _ ->
                selectedWindrichting = windCodes[pos].value
            }

            val bewolkingDisplays = (0..8).map { "$it/8" }
            val bewolkingValues = (0..8).map { it.toString() }
            acBewolking.setAdapter(ArrayAdapter(this@TellingBeheerScherm, android.R.layout.simple_list_item_1, bewolkingDisplays))
            val bewolkingValue = envelope.bewolking
            if (bewolkingValue.isNotBlank()) {
                val idx = bewolkingValues.indexOf(bewolkingValue)
                if (idx >= 0) {
                    acBewolking.setText(bewolkingDisplays[idx], false)
                    selectedBewolking = bewolkingValues[idx]
                }
            }
            acBewolking.setOnItemClickListener { _, _, pos, _ ->
                selectedBewolking = bewolkingValues[pos]
            }

            val windkrachtDisplays = buildList { add("<1bf"); addAll((1..12).map { "${it}bf" }) }
            val windkrachtValues = buildList { add("0"); addAll((1..12).map { it.toString() }) }
            acWindkracht.setAdapter(ArrayAdapter(this@TellingBeheerScherm, android.R.layout.simple_list_item_1, windkrachtDisplays))
            val windkrachtValue = envelope.windkracht
            if (windkrachtValue.isNotBlank()) {
                val idx = windkrachtValues.indexOf(windkrachtValue)
                if (idx >= 0) {
                    acWindkracht.setText(windkrachtDisplays[idx], false)
                    selectedWindkracht = windkrachtValues[idx]
                }
            }
            acWindkracht.setOnItemClickListener { _, _, pos, _ ->
                selectedWindkracht = windkrachtValues[pos]
            }

            val neerslagCodes = snapshot.codesByCategory["neerslag"].orEmpty()
            val neerslagLabels = neerslagCodes.map { it.text }
            val neerslagValuesByLabel = neerslagCodes.associate { it.text to it.value }
            acNeerslag.setAdapter(ArrayAdapter(this@TellingBeheerScherm, android.R.layout.simple_list_item_1, neerslagLabels))
            findMatchingLabel(envelope.neerslag, neerslagCodes)?.let { label ->
                acNeerslag.setText(label, false)
                selectedNeerslag = neerslagValuesByLabel[label] ?: envelope.neerslag
            }
            acNeerslag.setOnItemClickListener { _, _, pos, _ ->
                selectedNeerslag = neerslagCodes[pos].value
            }

            val typeCodesAll = snapshot.codesByCategory["typetelling_trek"].orEmpty()
            val typeCodes = typeCodesAll.filterNot { c ->
                val key = c.key ?: ""
                key.contains("_sound") ||
                    key.contains("_ringen") ||
                    key.startsWith("samplingrate_") ||
                    key.startsWith("gain_") ||
                    key.startsWith("verstoring_")
            }
            val typeLabels = typeCodes.map { it.text }
            val typeValuesByLabel = typeCodes.associate { it.text to it.value }
            acTypeTelling.setAdapter(ArrayAdapter(this@TellingBeheerScherm, android.R.layout.simple_list_item_1, typeLabels))
            findMatchingLabel(envelope.typetelling, typeCodes)?.let { label ->
                acTypeTelling.setText(label, false)
                selectedTypeTelling = typeValuesByLabel[label] ?: envelope.typetelling
            }
            acTypeTelling.setOnItemClickListener { _, _, pos, _ ->
                selectedTypeTelling = typeCodes[pos].value
            }
        }

        btnAnnuleer.setOnClickListener { dialog.dismiss() }
        btnOk.setOnClickListener {
            val datePart = etDatum.text?.toString()?.trim().orEmpty()
            val timePart = etTijd.text?.toString()?.trim().orEmpty().ifBlank { "00:00" }
            val finalBegintijd = if (datePart.isNotBlank()) {
                parseEpoch(datePart, timePart, selectedBegintijdEpoch).toString()
            } else {
                selectedBegintijdEpoch.toString()
            }

            val windkrachtText = acWindkracht.text?.toString()?.trim().orEmpty()
            val bewolkingText = acBewolking.text?.toString()?.trim().orEmpty()

            val newTelpostId = selectedTelpostId.ifBlank { envelope.telpostid }
            val newWindrichting = (selectedWindrichting ?: acWindrichting.text?.toString()?.trim().orEmpty())
            val newWindkracht = (selectedWindkracht ?: windkrachtValueFromDisplay(windkrachtText))
            val newBewolking = (selectedBewolking ?: bewolkingValueFromDisplay(bewolkingText))
            val newNeerslag = (selectedNeerslag ?: acNeerslag.text?.toString()?.trim().orEmpty())
            val newTypeTelling = (selectedTypeTelling ?: acTypeTelling.text?.toString()?.trim().orEmpty())

            val updates = MetadataUpdates(
                telpostid = changedOrNull(newTelpostId, envelope.telpostid),
                begintijd = changedOrNull(finalBegintijd, envelope.begintijd),
                tellers = changedOrNull(etTellers.text?.toString()?.trim().orEmpty(), envelope.tellers),
                weer = changedOrNull(etWeerOpmerking.text?.toString()?.trim().orEmpty(), envelope.weer),
                opmerkingen = changedOrNull(etOpmerkingen.text?.toString()?.trim().orEmpty(), envelope.opmerkingen),
                windrichting = changedOrNull(newWindrichting, envelope.windrichting),
                windkracht = changedOrNull(newWindkracht, envelope.windkracht),
                temperatuur = changedOrNull(etTemperatuur.text?.toString()?.trim().orEmpty(), envelope.temperatuur),
                bewolking = changedOrNull(newBewolking, envelope.bewolking),
                neerslag = changedOrNull(newNeerslag, envelope.neerslag),
                zicht = changedOrNull(etZicht.text?.toString()?.trim().orEmpty(), envelope.zicht),
                hpa = changedOrNull(etLuchtdruk.text?.toString()?.trim().orEmpty(), envelope.hpa),
                typetelling = changedOrNull(newTypeTelling, envelope.typetelling)
            )

            currentEnvelope = toolset.updateMetadata(envelope, updates)
            hasUnsavedChanges = true
            currentEnvelope?.let { updateDetailView(it) }
            dialog.dismiss()
        }

        dialog.show()
        // dialog is a platform Dialog (not AlertDialog)
        PopupThemeHelper.applyDialogWindow(dialog, this)
    }

    /**
     * Show a time picker dialog with hour and minute spinners.
     */
    private fun showTimePickerDialog(
        targetEditText: TextInputEditText,
        currentEpoch: Long,
        onTimeSelected: (Long) -> Unit
    ) {
        val cal = Calendar.getInstance()
        if (currentEpoch > 0) {
            cal.timeInMillis = currentEpoch * 1000
        }

        val startHour = cal.get(Calendar.HOUR_OF_DAY)
        val startMinute = cal.get(Calendar.MINUTE)

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(48, 32, 48, 16)
        }

        val hourPicker = NumberPicker(this).apply {
            minValue = 0
            maxValue = 23
            value = startHour
            wrapSelectorWheel = true
        }

        val minutePicker = NumberPicker(this).apply {
            minValue = 0
            maxValue = 59
            value = startMinute
            wrapSelectorWheel = true
            setFormatter { v -> v.toString().padStart(2, '0') }
        }

        // Auto-increment hour when going 59->0 or 0->59
        minutePicker.setOnValueChangedListener { _, _, newVal ->
            if (newVal == 0 && startMinute == 59) {
                hourPicker.value = (hourPicker.value + 1) % 24
            } else if (newVal == 59 && startMinute == 0) {
                hourPicker.value = if (hourPicker.value == 0) 23 else hourPicker.value - 1
            }
        }

        row.addView(hourPicker, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(minutePicker, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val dlg = AlertDialog.Builder(this)
            .setTitle(getString(R.string.beheer_tijd_kiezen))
            .setView(row)
            .setPositiveButton(getString(R.string.dlg_ok)) { _, _ ->
                val hh = hourPicker.value.toString().padStart(2, '0')
                val mm = minutePicker.value.toString().padStart(2, '0')
                targetEditText.setText(getString(R.string.beheer_time_hhmm, hh, mm))

                // Calculate new epoch
                val newCal = Calendar.getInstance()
                if (currentEpoch > 0) {
                    newCal.timeInMillis = currentEpoch * 1000
                }
                newCal.set(Calendar.HOUR_OF_DAY, hourPicker.value)
                newCal.set(Calendar.MINUTE, minutePicker.value)
                newCal.set(Calendar.SECOND, 0)

                onTimeSelected(newCal.timeInMillis / 1000)
            }
            .setNegativeButton(getString(R.string.annuleer), null)
            .show()

        DialogStyler.apply(dlg)
    }

    private fun showAddRecordDialog() {
        showFullRecordDialog(null, null)
    }

    private fun showEditRecordDialog(index: Int, item: ServerTellingDataItem) {
        showFullRecordDialog(index, item)
    }

    /**
     * Show a comprehensive dialog for editing or adding a record.
     * Includes species selection with searchable dropdown and all annotation fields.
     *
     * @param index Record index (null for adding new record)
     * @param existingItem Existing record to edit (null for adding new record)
     */
    private fun showFullRecordDialog(index: Int?, existingItem: ServerTellingDataItem?) {
        val envelope = currentEnvelope ?: return
        val isEditing = index != null && existingItem != null

        val dialogView = layoutInflater.inflate(R.layout.dialog_edit_record_full, null)

        // Find all views
        val acSoort = dialogView.findViewById<AutoCompleteTextView>(R.id.acSoort)
        val etAantal = dialogView.findViewById<TextInputEditText>(R.id.etAantal)
        val etAantalterug = dialogView.findViewById<TextInputEditText>(R.id.etAantalterug)
        val etLokaal = dialogView.findViewById<TextInputEditText>(R.id.etLokaal)
        val btnCompass = dialogView.findViewById<Button>(R.id.btn_compass)
        val tvSelectedDirection = dialogView.findViewById<TextView>(R.id.tv_selected_sighting_direction)
        val acLeeftijd = dialogView.findViewById<AutoCompleteTextView>(R.id.acLeeftijd)
        val acGeslacht = dialogView.findViewById<AutoCompleteTextView>(R.id.acGeslacht)
        val acKleed = dialogView.findViewById<AutoCompleteTextView>(R.id.acKleed)
        val cbMarkeren = dialogView.findViewById<android.widget.CheckBox>(R.id.cbMarkeren)
        val cbMarkerenLokaal = dialogView.findViewById<android.widget.CheckBox>(R.id.cbMarkerenLokaal)
        val etOpmerkingen = dialogView.findViewById<TextInputEditText>(R.id.etRecordOpmerkingen)

        // State variables
        var selectedSoortId = existingItem?.soortid ?: ""
        var selectedSightingDirection = existingItem?.sightingdirection ?: ""
        var selectedLeeftijd = existingItem?.leeftijd ?: ""
        var selectedGeslacht = existingItem?.geslacht ?: ""
        var selectedKleed = existingItem?.kleed ?: ""

        // Prefill existing values
        if (isEditing) {
            val record = requireNotNull(existingItem)
            acSoort.setText(record.soortid)
            etAantal.setText(record.aantal)
            etAantalterug.setText(record.aantalterug)
            etLokaal.setText(record.lokaal)
            acLeeftijd.setText(record.leeftijd)
            acGeslacht.setText(record.geslacht)
            acKleed.setText(record.kleed)
            cbMarkeren.isChecked = record.markeren == "1"
            cbMarkerenLokaal.isChecked = record.markerenlokaal == "1"
            etOpmerkingen.setText(record.opmerkingen)
        }

        // Load species and annotation data
        lifecycleScope.launch {
            try {
                // Load species data
                val snapshot = withContext(Dispatchers.IO) {
                    ServerDataCache.getOrLoad(this@TellingBeheerScherm)
                }

                // Populate species dropdown
                val species = snapshot.speciesById.values.toList()
                    .sortedBy { it.soortnaam.lowercase(Locale.getDefault()) }

                val speciesLabels = species.map { "${it.soortnaam} (${it.soortid})" }
                val speciesIds = species.map { it.soortid }

                val speciesAdapter = ArrayAdapter(
                    this@TellingBeheerScherm,
                    android.R.layout.simple_dropdown_item_1line,
                    speciesLabels
                )
                acSoort.setAdapter(speciesAdapter)
                acSoort.threshold = 1 // Start filtering after 1 character

                // Set current species display name if editing
                if (isEditing && selectedSoortId.isNotBlank()) {
                    val currentIdx = speciesIds.indexOf(selectedSoortId)
                    if (currentIdx >= 0) {
                        acSoort.setText(speciesLabels[currentIdx], false)
                    }
                }

                acSoort.setOnItemClickListener { _, _, pos, _ ->
                    // Filter to find actual match
                    val selectedLabel = acSoort.adapter.getItem(pos) as String
                    val idx = speciesLabels.indexOf(selectedLabel)
                    if (idx >= 0) {
                        selectedSoortId = speciesIds[idx]
                    }
                }

                // Also handle manual text entry (allow typing soortid directly)
                acSoort.setOnFocusChangeListener { _, hasFocus ->
                    if (!hasFocus) {
                        val text = acSoort.text.toString().trim()
                        // Check if it's a known soortid
                        if (speciesIds.contains(text)) {
                            selectedSoortId = text
                        } else {
                            // Check if it matches a label
                            val idx = speciesLabels.indexOfFirst { it.equals(text, ignoreCase = true) }
                            if (idx >= 0) {
                                selectedSoortId = speciesIds[idx]
                            } else {
                                // Just use the entered text as soortid
                                selectedSoortId = text
                            }
                        }
                    }
                }

                // Load annotations
                withContext(Dispatchers.IO) {
                    AnnotationsManager.loadCache(this@TellingBeheerScherm)
                }
                val annotations = AnnotationsManager.getCached()

                // Set up compass button for sighting direction
                updateDirectionDisplay(tvSelectedDirection, selectedSightingDirection)
                btnCompass.setOnClickListener {
                    showCompassDialogForRecord(selectedSightingDirection) { newDirection ->
                        selectedSightingDirection = newDirection ?: ""
                        updateDirectionDisplay(tvSelectedDirection, selectedSightingDirection)
                    }
                }

                // Populate leeftijd dropdown - use waarde (server code) for values
                val leeftijdOptions = listOf("") + (annotations["leeftijd"]?.map { it.waarde ?: "" } ?: emptyList())
                val leeftijdLabels = listOf("(geen)") + (annotations["leeftijd"]?.map { it.tekst } ?: emptyList())
                val leeftijdAdapter = ArrayAdapter(this@TellingBeheerScherm, android.R.layout.simple_list_item_1, leeftijdLabels)
                acLeeftijd.setAdapter(leeftijdAdapter)
                if (selectedLeeftijd.isNotBlank()) {
                    val idx = leeftijdOptions.indexOf(selectedLeeftijd)
                    if (idx >= 0) acLeeftijd.setText(leeftijdLabels[idx], false)
                }
                acLeeftijd.setOnItemClickListener { _, _, pos, _ ->
                    selectedLeeftijd = leeftijdOptions[pos]
                }

                // Populate geslacht dropdown - use waarde (server code) for values
                val geslachtOptions = listOf("") + (annotations["geslacht"]?.map { it.waarde ?: "" } ?: emptyList())
                val geslachtLabels = listOf("(geen)") + (annotations["geslacht"]?.map { it.tekst } ?: emptyList())
                val geslachtAdapter = ArrayAdapter(this@TellingBeheerScherm, android.R.layout.simple_list_item_1, geslachtLabels)
                acGeslacht.setAdapter(geslachtAdapter)
                if (selectedGeslacht.isNotBlank()) {
                    val idx = geslachtOptions.indexOf(selectedGeslacht)
                    if (idx >= 0) acGeslacht.setText(geslachtLabels[idx], false)
                }
                acGeslacht.setOnItemClickListener { _, _, pos, _ ->
                    selectedGeslacht = geslachtOptions[pos]
                }

                // Populate kleed dropdown - use waarde (server code) for values
                val kleedOptions = listOf("") + (annotations["kleed"]?.map { it.waarde ?: "" } ?: emptyList())
                val kleedLabels = listOf("(geen)") + (annotations["kleed"]?.map { it.tekst } ?: emptyList())
                val kleedAdapter = ArrayAdapter(this@TellingBeheerScherm, android.R.layout.simple_list_item_1, kleedLabels)
                acKleed.setAdapter(kleedAdapter)
                if (selectedKleed.isNotBlank()) {
                    val idx = kleedOptions.indexOf(selectedKleed)
                    if (idx >= 0) acKleed.setText(kleedLabels[idx], false)
                }
                acKleed.setOnItemClickListener { _, _, pos, _ ->
                    selectedKleed = kleedOptions[pos]
                }

            } catch (e: Exception) {
                Log.w(TAG, "Failed to load species/annotation data: ${e.message}", e)
                Toast.makeText(this@TellingBeheerScherm, getString(R.string.beheer_soorten_niet_geladen), Toast.LENGTH_SHORT).show()
            }
        }

        val title = if (isEditing) {
            getString(R.string.beheer_record_volledig_bewerken)
        } else {
            getString(R.string.beheer_record_toevoegen)
        }

        val dlg2 = AlertDialog.Builder(this)
            .setTitle(title)
            .setView(dialogView)
            .setPositiveButton(if (isEditing) getString(R.string.beheer_opslaan) else getString(R.string.telling_add)) { _, _ ->
                // Get final soortid from the text field if not set
                if (selectedSoortId.isBlank()) {
                    val text = acSoort.text.toString().trim()
                    // Try to extract soortid from "naam (id)" format
                    val match = Regex("\\(([^)]+)\\)$").find(text)
                    selectedSoortId = match?.groupValues?.get(1) ?: text
                }

                if (selectedSoortId.isBlank()) {
                    Toast.makeText(this, getString(R.string.beheer_soort_verplicht), Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }

                // All numeric fields must be "0" when empty/blank, not ""
                // Server expects string values, empty strings must be "" for non-numeric fields
                val aantalRaw = etAantal.text?.toString()?.trim() ?: ""
                val aantalterugRaw = etAantalterug.text?.toString()?.trim() ?: ""
                val lokaalRaw = etLokaal.text?.toString()?.trim() ?: ""
                val opmerkingen = etOpmerkingen.text?.toString() ?: ""

                // Numeric fields: use "0" when blank
                val aantal = aantalRaw.ifBlank { "0" }
                val aantalterug = aantalterugRaw.ifBlank { "0" }
                val lokaal = lokaalRaw.ifBlank { "0" }

                // Checkboxes: "0" or "1" (never "")
                val markeren = if (cbMarkeren.isChecked) "1" else "0"
                val markerenlokaal = if (cbMarkerenLokaal.isChecked) "1" else "0"

                // Calculate totaalaantal
                val aantalInt = aantal.toIntOrNull() ?: 0
                val aantalterugInt = aantalterug.toIntOrNull() ?: 0
                val lokaalInt = lokaal.toIntOrNull() ?: 0
                val totaal = aantalInt + aantalterugInt + lokaalInt

                if (isEditing) {
                    val record = requireNotNull(existingItem)
                    val idx = requireNotNull(index)
                    val updatedRecord = record.copy(
                        soortid = selectedSoortId,
                        aantal = aantal,
                        aantalterug = aantalterug,
                        lokaal = lokaal,
                        totaalaantal = totaal.toString(),
                        sightingdirection = selectedSightingDirection,
                        leeftijd = selectedLeeftijd,
                        geslacht = selectedGeslacht,
                        kleed = selectedKleed,
                        markeren = markeren,
                        markerenlokaal = record.markerenlokaal,
                        opmerkingen = opmerkingen
                    )
                    currentEnvelope = toolset.updateRecord(envelope, idx, updatedRecord)
                } else {
                    // Create new record with all fields properly set
                    // Numeric fields must be "0" when blank, not ""
                    val nowEpoch = (System.currentTimeMillis() / 1000L).toString()
                    val currentTimestamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
                        .format(Date())

                    val newRecord = ServerTellingDataItem(
                        // IDs will be set by addRecord
                        idLocal = "",
                        tellingid = "",
                        soortid = selectedSoortId,
                        aantal = aantal,
                        richting = "",
                        aantalterug = aantalterug,
                        richtingterug = "",
                        sightingdirection = selectedSightingDirection,
                        lokaal = lokaal,
                        aantal_plus = "0",
                        aantalterug_plus = "0",
                        lokaal_plus = "0",
                        markeren = markeren,
                        markerenlokaal = markerenlokaal,
                        geslacht = selectedGeslacht,
                        leeftijd = selectedLeeftijd,
                        kleed = selectedKleed,
                        opmerkingen = opmerkingen,
                        trektype = "",
                        teltype = "",
                        location = "",
                        height = "",
                        tijdstip = nowEpoch,
                        groupid = "",
                        uploadtijdstip = currentTimestamp,
                        totaalaantal = totaal.toString()
                    )
                    currentEnvelope = toolset.addRecord(envelope, newRecord, generateId = true)
                }

                hasUnsavedChanges = true
                currentEnvelope?.let {
                    updateRecordsList(it)
                    updateDetailView(it)
                }
            }
            .setNegativeButton(getString(R.string.annuleer), null)
            .show()

        DialogStyler.apply(dlg2)
    }

    private fun showDeleteRecordDialog(index: Int, item: ServerTellingDataItem) {
        val envelope = currentEnvelope ?: return

        val dlg3 = AlertDialog.Builder(this)
            .setTitle(getString(R.string.beheer_record_verwijderen))
            .setMessage(getString(R.string.beheer_record_verwijder_msg, index + 1, item.soortid))
            .setPositiveButton(getString(R.string.beheer_verwijderen)) { _, _ ->
                currentEnvelope = toolset.deleteRecord(envelope, index)
                hasUnsavedChanges = true
                currentEnvelope?.let {
                    updateRecordsList(it)
                    updateDetailView(it)
                }
            }
            .setNegativeButton(getString(R.string.annuleer), null)
            .show()

        DialogStyler.apply(dlg3)
    }

    private fun showDeleteTellingDialog(filename: String) {
        val dlg4 = AlertDialog.Builder(this)
            .setTitle(getString(R.string.beheer_verwijder_bevestig_titel))
            .setMessage(getString(R.string.beheer_verwijder_bevestig_msg, filename))
            .setPositiveButton(getString(R.string.beheer_verwijderen)) { _, _ ->
                deleteTelling(filename)
            }
            .setNegativeButton(getString(R.string.annuleer), null)
            .show()

        DialogStyler.apply(dlg4)
    }

    private fun deleteTelling(filename: String) {
        lifecycleScope.launch {
            try {
                val success = withContext(Dispatchers.IO) {
                    toolset.deleteTelling(filename)
                }

                if (success) {
                    Toast.makeText(this@TellingBeheerScherm, getString(R.string.beheer_verwijderd), Toast.LENGTH_SHORT).show()
                    showListView()
                } else {
                    Toast.makeText(this@TellingBeheerScherm, getString(R.string.beheer_verwijder_fout), Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                Toast.makeText(this@TellingBeheerScherm, getString(R.string.beheer_fout, e.message ?: ""), Toast.LENGTH_SHORT).show()
            }
        }
    }

    private suspend fun syncEditedEnvelopeToRoom(envelope: ServerTellingEnvelope) {
        hybridRepository.replaceTellingSnapshotInRoom(envelope, status = "edited")
    }

    private fun saveCurrentTelling() {
        val filename = currentFilename ?: return
        val envelope = currentEnvelope ?: return

        val dlg5 = AlertDialog.Builder(this)
            .setTitle(getString(R.string.beheer_upload_bevestig_titel))
            .setMessage(getString(R.string.beheer_upload_bevestig_msg))
            .setPositiveButton(getString(R.string.beheer_upload_en_opslaan)) { _, _ ->
                performSaveAndUpload(filename, envelope)
            }
            .setNegativeButton(getString(R.string.beheer_alleen_opslaan)) { _, _ ->
                performSaveOnly(filename, envelope)
            }
            .setNeutralButton(getString(R.string.annuleer), null)
            .show()

        DialogStyler.apply(dlg5)
    }

    /**
     * Save locally only without uploading to server.
     */
    private fun performSaveOnly(filename: String, envelope: ServerTellingEnvelope) {
        lifecycleScope.launch {
            try {
                val success = withContext(Dispatchers.IO) {
                    toolset.saveTelling(envelope, filename)
                }

                if (success) {
                    withContext(Dispatchers.IO) {
                        syncEditedEnvelopeToRoom(envelope)
                    }
                    TellingUploadFlags.markNotSent(this@TellingBeheerScherm, envelope.tellingid, envelope.onlineid)
                    hasUnsavedChanges = false
                    Toast.makeText(this@TellingBeheerScherm, getString(R.string.beheer_opgeslagen), Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this@TellingBeheerScherm, getString(R.string.beheer_opslaan_fout), Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Save only failed: ${e.message}", e)
                Toast.makeText(this@TellingBeheerScherm, getString(R.string.beheer_fout, e.message ?: ""), Toast.LENGTH_SHORT).show()
            }
        }
    }

    /**
     * Save locally and upload to server (like Afronden in TellingScherm).
     */
    private fun performSaveAndUpload(filename: String, envelope: ServerTellingEnvelope) {
        lifecycleScope.launch {
            try {
                // First save locally
                val saveSuccess = withContext(Dispatchers.IO) {
                    toolset.saveTelling(envelope, filename)
                }

                if (!saveSuccess) {
                    Toast.makeText(this@TellingBeheerScherm, getString(R.string.beheer_opslaan_fout), Toast.LENGTH_SHORT).show()
                    return@launch
                }

                // Show uploading toast
                Toast.makeText(this@TellingBeheerScherm, getString(R.string.beheer_uploading), Toast.LENGTH_SHORT).show()

                val uploadCore = TellingUploadCore(this@TellingBeheerScherm)
                val finalEnvelope = uploadCore.prepareEnvelopeForUpload(
                    sourceEnvelope = envelope,
                    useStoredOnlineIdWhenBlank = false,
                    now = Date()
                )
                withContext(Dispatchers.IO) {
                    syncEditedEnvelopeToRoom(finalEnvelope)
                }
                val uploadResult = withContext(Dispatchers.IO) {
                    uploadCore.uploadPrepared(
                        TellingUploadCore.UploadRequest(
                            mode = TellingUploadCore.Mode.EDITOR_UPLOAD,
                            preparedEnvelope = finalEnvelope,
                            persistReturnedOnlineId = false,
                            persistPreparedEnvelopeToPrefs = false,
                            markTellingSent = false
                        )
                    )
                }

                if (uploadResult.success) {
                    hasUnsavedChanges = false
                    clearPendingUpload()

                    val returnedOnlineId = uploadResult.effectiveOnlineId
                    val effectiveOnline = returnedOnlineId ?: finalEnvelope.onlineid
                    TellingUploadFlags.markSent(this@TellingBeheerScherm, finalEnvelope.tellingid, effectiveOnline)

                    val updatedEnvelope = finalEnvelope.copy(onlineid = effectiveOnline)
                    currentEnvelope = updatedEnvelope

                    withContext(Dispatchers.IO) {
                        if (filename == "active_telling.json") {
                            TellingEnvelopePersistence(this@TellingBeheerScherm, safHelper).archiveSavedEnvelope(finalEnvelope.tellingid, effectiveOnline)
                        } else {
                            toolset.saveTelling(updatedEnvelope, filename)
                        }
                    }
                    updateDetailView(updatedEnvelope)

                    val dlg7 = AlertDialog.Builder(this@TellingBeheerScherm)
                        .setTitle(getString(R.string.beheer_upload_succes_titel))
                        .setMessage(getString(R.string.beheer_upload_succes_msg))
                        .setPositiveButton("OK", null)
                        .show()

                    DialogStyler.apply(dlg7)
                } else {
                    markPendingUpload()
                    val dlg8 = AlertDialog.Builder(this@TellingBeheerScherm)
                        .setTitle(getString(R.string.beheer_upload_fout_titel))
                        .setMessage(getString(R.string.beheer_upload_fout_msg, uploadResult.errorMessage ?: uploadResult.responseText))
                        .setPositiveButton("OK", null)
                        .show()

                    DialogStyler.apply(dlg8)
                }
            } catch (e: Exception) {
                markPendingUpload()
                Log.w(TAG, "Save and upload failed: ${e.message}", e)
                val dlg9 = AlertDialog.Builder(this@TellingBeheerScherm)
                    .setTitle(getString(R.string.beheer_upload_fout_titel))
                    .setMessage(getString(R.string.beheer_fout, e.message ?: ""))
                    .setPositiveButton(getString(R.string.dlg_ok), null)
                    .show()

                DialogStyler.apply(dlg9)
            }
        }
    }


    private fun showUnsavedChangesDialog() {
        val dlgUnsaved = AlertDialog.Builder(this)
            .setTitle(getString(R.string.beheer_unsaved_titel))
            .setMessage(getString(R.string.beheer_unsaved_msg))
            .setPositiveButton(getString(R.string.beheer_opslaan)) { _, _ ->
                saveCurrentTelling()
                showListView()
            }
            .setNegativeButton(getString(R.string.beheer_unsaved_negeren)) { _, _ ->
                showListView()
            }
            .setNeutralButton(getString(R.string.annuleer), null)
            .show()

        DialogStyler.apply(dlgUnsaved)
    }

    private fun updateDetailView(envelope: ServerTellingEnvelope) {
        tvDetailInfo.text = getString(R.string.beheer_telling_info, envelope.data.size,
            envelope.data.map { it.soortid }.toSet().size)
        tvDetailTelpost.text = getString(
            R.string.beheer_detail_telpost_tellers,
            envelope.telpostid,
            envelope.tellers
        )
    }

    private fun updateActionButtonsState() {
        val selected = tellingenAdapter.getSelectedFilenames()
        val selectedCount = selected.size
        btnDeleteSelected.isEnabled = selectedCount > 0
        btnDeleteSelected.text = if (selectedCount > 0) {
            getString(R.string.beheer_verwijderen) + " (" + selectedCount + ")"
        } else {
            getString(R.string.beheer_verwijderen)
        }

        val unsentSelected = tellingenList.filter {
            selected.contains(it.filename) && !TellingUploadFlags.isSent(this, it.tellingId, it.onlineId)
        }
        btnUploadSelected.isEnabled = unsentSelected.isNotEmpty()
    }

    private fun selectUnsentTellingen() {
        val unsentFilenames = tellingenList.filter {
            !TellingUploadFlags.isSent(this, it.tellingId, it.onlineId)
        }.map { it.filename }

        tellingenAdapter.setSelectedFilenames(unsentFilenames)
        Toast.makeText(this, "${unsentFilenames.size} niet-verzonden telling(en) geselecteerd", Toast.LENGTH_SHORT).show()
    }

    private fun reopenTelling(info: TellingFileInfo, envelope: ServerTellingEnvelope) {
        AlertDialog.Builder(this)
            .setTitle("Telling Heropenen & Hervatten")
            .setMessage("Wil je deze telling (${info.filename}) heropenen in het tellingscherm om waarnemingen te bewerken, toe te voegen of opnieuw te verzenden?")
            .setPositiveButton("Heropenen") { _, _ ->
                lifecycleScope.launch {
                    try {
                        val initialTid = envelope.tellingid.ifBlank { info.tellingId.orEmpty() }
                        val initialOid = envelope.onlineid.ifBlank { info.onlineId.orEmpty() }

                        // Merge live Room DB records with file envelope data to guarantee zero data loss
                        val liveRoomItems = withContext(Dispatchers.IO) {
                            VoiceTallyDatabase.getDatabase(this@TellingBeheerScherm)
                                .tellingDao()
                                .getWaarnemingenList(initialTid, initialOid)
                        }.map { it.toServerItem() }

                        val mergedMap = LinkedHashMap<String, com.yvesds.vt5.net.ServerTellingDataItem>()
                        envelope.data.forEach { item ->
                            val key = item.idLocal.takeIf { it.isNotBlank() }
                                ?: item.groupid.takeIf { it.isNotBlank() }
                                ?: "${item.tijdstip}_${item.soortid}_${item.aantal}_${item.aantalterug}"
                            mergedMap[key] = item
                        }
                        liveRoomItems.forEach { item ->
                            val key = item.idLocal.takeIf { it.isNotBlank() }
                                ?: item.groupid.takeIf { it.isNotBlank() }
                                ?: "${item.tijdstip}_${item.soortid}_${item.aantal}_${item.aantalterug}"
                            if (!mergedMap.containsKey(key)) {
                                mergedMap[key] = item
                            }
                        }

                        val mergedEnvelope = envelope.copy(data = mergedMap.values.toList())
                        val uploadCore = TellingUploadCore(this@TellingBeheerScherm)
                        val preparedBase = uploadCore.prepareEnvelopeForUpload(
                            sourceEnvelope = mergedEnvelope,
                            useStoredOnlineIdWhenBlank = false,
                            now = Date()
                        )
                        val restoreTellingId = preparedBase.tellingid.ifBlank { info.tellingId.orEmpty() }
                        val restoreOnlineId = preparedBase.onlineid.ifBlank { info.onlineId.orEmpty() }
                        val prepared = preparedBase.copy(
                            tellingid = restoreTellingId,
                            onlineid = restoreOnlineId,
                            data = preparedBase.data.map { item ->
                                item.copy(
                                    tellingid = item.tellingid.ifBlank { restoreTellingId }
                                )
                            }
                        )
                        val reconstructedSpeciesIds = prepared.data
                            .asSequence()
                            .map { it.soortid.trim() }
                            .filter { it.isNotBlank() }
                            .distinct()
                            .toList()

                        uploadCore.persistPreparedEnvelopeToPrefs(prepared)

                        // Keep reopen flow consistent with SoortSelectie: set telpost + species preselection.
                        prepared.telpostid
                            .takeIf { it.isNotBlank() }
                            ?.let { TellingSessionManager.setTelpost(it) }
                        TellingSessionManager.setPreselectedSoorten(reconstructedSpeciesIds)

                        getSharedPreferences("vt5_prefs", MODE_PRIVATE)
                            .edit()
                            .putString("pref_telling_id", restoreTellingId)
                            .putString("pref_online_id", restoreOnlineId)
                            .apply()

                        val intent = Intent(this@TellingBeheerScherm, TellingScherm::class.java).apply {
                            putExtra(TellingScherm.EXTRA_RESTORE_PENDING_TELLING, true)
                            putExtra(TellingScherm.EXTRA_RESTORE_TELLING_ID, restoreTellingId)
                            putExtra(TellingScherm.EXTRA_RESTORE_ONLINE_ID, restoreOnlineId)
                        }
                        startActivity(intent)
                        finish()
                    } catch (_: CancellationException) {
                        Log.i(TAG, "Heropenen-couroutine geannuleerd tijdens navigatie")
                    } catch (e: Exception) {
                        Toast.makeText(this@TellingBeheerScherm, "Fout bij heropenen: ${e.message}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("Annuleren", null)
            .show()
            .also { DialogStyler.apply(it) }
    }

    private fun performBatchUpload() {
        val selected = tellingenAdapter.getSelectedFilenames()
        val unsentFiles = tellingenList.filter {
            selected.contains(it.filename) && !TellingUploadFlags.isSent(this, it.tellingId, it.onlineId)
        }

        if (unsentFiles.isEmpty()) {
            Toast.makeText(this, "Geen niet-verzonden tellingen geselecteerd", Toast.LENGTH_SHORT).show()
            return
        }

        val dialogView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 36, 48, 36)
        }

        val tvProgressTitle = TextView(this).apply {
            text = "Batch Upload van Tellingen"
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
        }

        val progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = unsentFiles.size
            progress = 0
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = 24
                bottomMargin = 24
            }
        }

        val tvLog = TextView(this).apply {
            text = "Starten met uploaden van ${unsentFiles.size} telling(en)...\n"
            textSize = 12f
            setTextColor(Color.LTGRAY)
            setBackgroundColor(Color.parseColor("#22FFFFFF"))
            setPadding(16, 16, 16, 16)
        }

        dialogView.addView(tvProgressTitle)
        dialogView.addView(progressBar)
        dialogView.addView(tvLog)

        val progressDialog = AlertDialog.Builder(this)
            .setTitle("Tellingen Uploaden")
            .setView(dialogView)
            .setCancelable(false)
            .create()

        DialogStyler.apply(progressDialog)
        progressDialog.show()

        lifecycleScope.launch {
            val uploadCore = TellingUploadCore(this@TellingBeheerScherm)
            var successCount = 0
            var failCount = 0

            unsentFiles.forEachIndexed { index, info ->
                val currentNum = index + 1
                progressBar.progress = currentNum
                tvLog.append("\n[$currentNum/${unsentFiles.size}] Verwerken: ${info.filename}...")

                val envelope = withContext(Dispatchers.IO) { toolset.loadTelling(info.filename) }
                if (envelope == null) {
                    tvLog.append("\n  ✗ Fout: Kon bestand niet laden.")
                    failCount++
                    return@forEachIndexed
                }

                val prepared = uploadCore.prepareEnvelopeForUpload(
                    sourceEnvelope = envelope,
                    useStoredOnlineIdWhenBlank = false,
                    now = Date()
                )
                val result = withContext(Dispatchers.IO) {
                    uploadCore.uploadPrepared(
                        TellingUploadCore.UploadRequest(
                            mode = TellingUploadCore.Mode.EDITOR_UPLOAD,
                            preparedEnvelope = prepared,
                            markTellingSent = true,
                            persistReturnedOnlineId = true
                        )
                    )
                }

                if (result.success) {
                    successCount++
                    val returnedOnlineId = result.effectiveOnlineId ?: prepared.onlineid
                    TellingUploadFlags.markSent(this@TellingBeheerScherm, prepared.tellingid, returnedOnlineId)

                    val updatedEnvelope = prepared.copy(onlineid = returnedOnlineId)
                    withContext(Dispatchers.IO) {
                        if (info.filename == "active_telling.json") {
                            TellingEnvelopePersistence(this@TellingBeheerScherm, safHelper).archiveSavedEnvelope(prepared.tellingid, returnedOnlineId)
                        } else {
                            toolset.saveTelling(updatedEnvelope, info.filename)
                        }
                    }

                    tvLog.append("\n  ✓ Geslaagd! (OnlineID: $returnedOnlineId)")
                } else {
                    failCount++
                    tvLog.append("\n  ✗ Mislukt: ${result.errorMessage ?: result.responseText}")
                }
            }

            progressBar.progress = unsentFiles.size
            tvLog.append("\n\n=== Voltooid ===")
            tvLog.append("\nGeslaagd: $successCount, Mislukt: $failCount")

            delay(1500)
            progressDialog.dismiss()

            Toast.makeText(this@TellingBeheerScherm, "Batch Upload klaar! $successCount geüpload.", Toast.LENGTH_LONG).show()
            loadTellingenList()
        }
    }

    private fun showDeleteMultipleTellingenDialog(filenames: List<String>) {
        val message = getString(R.string.beheer_verwijder_meerdere_msg, filenames.size)
        val dlgMulti = AlertDialog.Builder(this)
            .setTitle(getString(R.string.beheer_verwijder_bevestig_titel))
            .setMessage(message)
            .setPositiveButton(getString(R.string.beheer_verwijderen)) { _, _ ->
                deleteMultipleTellingen(filenames)
            }
            .setNegativeButton(getString(R.string.annuleer), null)
            .show()

        DialogStyler.apply(dlgMulti)
    }

    private fun deleteMultipleTellingen(filenames: List<String>) {
        lifecycleScope.launch {
            var deletedCount = 0
            try {
                withContext(Dispatchers.IO) {
                    filenames.forEach { filename ->
                        if (toolset.deleteTelling(filename)) {
                            deletedCount++
                        }
                    }
                }
            } finally {
                Toast.makeText(
                    this@TellingBeheerScherm,
                    getString(R.string.beheer_verwijderd_meerdere, deletedCount),
                    Toast.LENGTH_SHORT
                ).show()
                showListView()
            }
        }
    }

    @Suppress("UseKtx")
    private fun markPendingUpload() {
        getSharedPreferences(PREFS_UPLOADS, MODE_PRIVATE)
            .edit { putBoolean(KEY_PENDING_UPLOADS, true) }
    }

    @Suppress("UseKtx")
    private fun clearPendingUpload() {
        getSharedPreferences(PREFS_UPLOADS, MODE_PRIVATE)
            .edit { putBoolean(KEY_PENDING_UPLOADS, false) }
    }

    // ========================================================================
    // ADAPTERS
    // ========================================================================

    @SuppressLint("NotifyDataSetChanged")
    private inner class TellingenAdapter(
        private val onClick: (TellingFileInfo) -> Unit,
        private val onSelectionChanged: () -> Unit
    ) : RecyclerView.Adapter<TellingenAdapter.ViewHolder>() {

        private var items: List<TellingFileInfo> = emptyList()
        private val selectedFilenames = mutableSetOf<String>()

        fun submitList(newItems: List<TellingFileInfo>) {
            items = newItems
            selectedFilenames.retainAll(items.map { it.filename }.toSet())
            notifyDataSetChanged()
            onSelectionChanged()
        }

        fun setSelectedFilenames(filenames: List<String>) {
            selectedFilenames.clear()
            selectedFilenames.addAll(filenames)
            notifyDataSetChanged()
            onSelectionChanged()
        }

        fun getSelectedFilenames(): List<String> = selectedFilenames.toList()

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_telling_beheer, parent, false)
            return ViewHolder(view)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            holder.bind(items[position])
        }

        override fun getItemCount() = items.size

        inner class ViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
            private val tvFilename: TextView = itemView.findViewById(R.id.tvFilename)
            private val tvTellingId: TextView = itemView.findViewById(R.id.tvTellingId)
            private val tvInfo: TextView = itemView.findViewById(R.id.tvInfo)
            private val tvTimestamp: TextView = itemView.findViewById(R.id.tvTimestamp)
            private val tvBadge: TextView = itemView.findViewById(R.id.tvBadge)
            private val cbSelect: android.widget.CheckBox = itemView.findViewById(R.id.cbSelect)
            private val tvStatus: TextView = itemView.findViewById(R.id.tvStatus)

            fun bind(info: TellingFileInfo) {
                tvFilename.text = info.filename
                tvTellingId.text = info.onlineId?.takeIf { it.isNotBlank() } ?: "-"
                tvInfo.text = getString(R.string.beheer_telling_info, info.nrec, info.nsoort)

                val dateFormat = SimpleDateFormat("dd-MM-yyyy HH:mm", Locale.getDefault())
                tvTimestamp.text = dateFormat.format(Date(info.lastModified))

                val isSent = TellingUploadFlags.isSent(itemView.context, info.tellingId, info.onlineId)
                val isEdited = TellingUploadFlags.isEdited(itemView.context, info.tellingId)

                if (isEdited) {
                    tvBadge.visibility = View.VISIBLE
                    tvBadge.text = "✎ Edited"
                    tvBadge.setBackgroundColor(Color.parseColor("#29B6F6"))
                    tvBadge.setTextColor(Color.BLACK)
                } else if (info.isActive && !isSent) {
                    tvBadge.visibility = View.VISIBLE
                    tvBadge.text = "⚡ Onvolledig / Hersteld"
                    tvBadge.setBackgroundColor(Color.parseColor("#FBC02D"))
                    tvBadge.setTextColor(Color.BLACK)
                } else {
                    tvBadge.visibility = View.GONE
                }

                tvStatus.visibility = View.VISIBLE
                if (isSent) {
                    tvStatus.text = "✓ Status: Verzonden"
                    tvStatus.setTextColor(Color.parseColor("#4CAF50"))
                } else if (isEdited) {
                    tvStatus.text = "✎ Status: Bewerkt (niet verzonden)"
                    tvStatus.setTextColor(Color.parseColor("#29B6F6"))
                } else {
                    tvStatus.text = "⚠ Status: Niet verzonden"
                    tvStatus.setTextColor(Color.parseColor("#FF9800"))
                }

                cbSelect.setOnCheckedChangeListener(null)
                cbSelect.isChecked = selectedFilenames.contains(info.filename)
                cbSelect.setOnCheckedChangeListener { _, isChecked ->
                    if (isChecked) {
                        selectedFilenames.add(info.filename)
                    } else {
                        selectedFilenames.remove(info.filename)
                    }
                    onSelectionChanged()
                }

                itemView.setOnClickListener { onClick(info) }
            }
        }
    }

    @SuppressLint("NotifyDataSetChanged")
    private inner class RecordsAdapter(
        private val onEdit: (Int, ServerTellingDataItem) -> Unit,
        private val onDelete: (Int, ServerTellingDataItem) -> Unit
    ) : RecyclerView.Adapter<RecordsAdapter.ViewHolder>() {

        private var items: List<Pair<Int, ServerTellingDataItem>> = emptyList()
        private var speciesSnapshot: DataSnapshot? = null

        init {
            // Load species data asynchronously
            lifecycleScope.launch {
                try {
                    speciesSnapshot = withContext(Dispatchers.IO) {
                        ServerDataCache.getOrLoad(this@TellingBeheerScherm)
                    }
                    // Refresh all items to show species names
                    notifyDataSetChanged()
                } catch (e: Exception) {
                    Log.w(TAG, "Failed to load species data for adapter: ${e.message}")
                }
            }
        }

        fun submitList(newItems: List<Pair<Int, ServerTellingDataItem>>) {
            items = newItems
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_telling_record, parent, false)
            return ViewHolder(view)
        }

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val (index, item) = items[position]
            holder.bind(index, item)
        }

        override fun getItemCount() = items.size

        inner class ViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
            private val tvIndex: TextView = itemView.findViewById(R.id.tvIndex)
            private val tvSoortId: TextView = itemView.findViewById(R.id.tvSoortId)
            private val tvAantal: TextView = itemView.findViewById(R.id.tvAantal)
            private val tvAantalTerug: TextView = itemView.findViewById(R.id.tvAantalTerug)
            private val tvOpmerkingen: TextView = itemView.findViewById(R.id.tvOpmerkingen)
            private val btnEdit: ImageButton = itemView.findViewById(R.id.btnEdit)
            private val btnDelete: ImageButton = itemView.findViewById(R.id.btnDelete)

            fun bind(index: Int, item: ServerTellingDataItem) {
                tvIndex.text = getString(R.string.beheer_record_index, index + 1)

                val speciesName = speciesSnapshot?.speciesById?.get(item.soortid)?.soortnaam
                tvSoortId.text = if (speciesName != null) {
                    getString(R.string.beheer_record_soort, speciesName)
                } else {
                    getString(R.string.beheer_record_soort, item.soortid)
                }

                tvAantal.text = getString(R.string.beheer_record_aantal, item.aantal)
                tvAantalTerug.text = getString(R.string.beheer_record_aantal_terug, item.aantalterug)

                if (item.opmerkingen.isNotBlank()) {
                    tvOpmerkingen.visibility = View.VISIBLE
                    tvOpmerkingen.text = item.opmerkingen
                } else {
                    tvOpmerkingen.visibility = View.GONE
                }

                btnEdit.setOnClickListener { onEdit(index, item) }
                btnDelete.setOnClickListener { onDelete(index, item) }
            }
        }
    }

    private val directionLabelToCode = mapOf(
        "N" to "N", "NNO" to "NNE", "NO" to "NE", "ONO" to "ENE",
        "O" to "E", "OZO" to "ESE", "ZO" to "SE", "ZZO" to "SSE",
        "Z" to "S", "ZZW" to "SSW", "ZW" to "SW", "WZW" to "WSW",
        "W" to "W", "WNW" to "WNW", "NW" to "NW", "NNW" to "NNW"
    )

    private val directionButtonIds = listOf(
        R.id.btn_dir_n, R.id.btn_dir_nno, R.id.btn_dir_no, R.id.btn_dir_ono,
        R.id.btn_dir_o, R.id.btn_dir_ozo, R.id.btn_dir_zo, R.id.btn_dir_zzo,
        R.id.btn_dir_z, R.id.btn_dir_zzw, R.id.btn_dir_zw, R.id.btn_dir_wzw,
        R.id.btn_dir_w, R.id.btn_dir_wnw, R.id.btn_dir_nw, R.id.btn_dir_nnw
    )

    private fun updateDirectionDisplay(textView: TextView?, directionCode: String?) {
        if (textView == null) return
        if (directionCode.isNullOrBlank()) {
            textView.text = ""
        } else {
            val label = directionLabelToCode.entries.find { it.value == directionCode }?.key ?: directionCode
            textView.text = label
        }
    }

    private fun updateDirectionButtonColors(
        buttons: List<MaterialButton>,
        selectedLabel: String?,
        normalColor: Int,
        selectedColor: Int
    ) {
        buttons.forEach { btn ->
            val isSelected = btn.text.toString() == selectedLabel
            btn.backgroundTintList = ColorStateList.valueOf(
                if (isSelected) selectedColor else normalColor
            )
        }
    }

    private fun updateCompassSelectionText(textView: TextView, directionCode: String?) {
        if (directionCode == null) {
            textView.text = getString(R.string.compass_no_selection)
        } else {
            val label = directionLabelToCode.entries.find { it.value == directionCode }?.key ?: directionCode
            textView.text = getString(R.string.compass_selected, label)
        }
    }

    private fun showCompassDialogForRecord(
        initialDirection: String?,
        onDirectionSelected: (String?) -> Unit
    ) {
        val originalDirection = initialDirection
        var currentSelection = initialDirection

        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setContentView(R.layout.dialog_compass)
        dialog.setCancelable(true)

        val compassNeedleView = dialog.findViewById<CompassNeedleView>(R.id.compass_needle_view)
        val tvSelectedDirection = dialog.findViewById<TextView>(R.id.tv_selected_direction)
        val btnCancel = dialog.findViewById<Button>(R.id.btn_compass_cancel)
        val btnClear = dialog.findViewById<Button>(R.id.btn_compass_clear)
        val btnOk = dialog.findViewById<Button>(R.id.btn_compass_ok)

        val directionButtons = directionButtonIds.map { id ->
            dialog.findViewById<MaterialButton>(id)
        }

        val normalColor = getColor(R.color.vt5_dark_gray)
        val selectedColor = getColor(R.color.vt5_light_blue)

        val initialLabel = initialDirection?.let { code ->
            directionLabelToCode.entries.find { it.value == code }?.key
        }
        updateDirectionButtonColors(directionButtons, initialLabel, normalColor, selectedColor)
        updateCompassSelectionText(tvSelectedDirection, initialDirection)

        directionButtons.forEach { btn ->
            btn.setOnClickListener {
                val label = btn.text.toString()
                val code = directionLabelToCode[label] ?: label

                if (currentSelection == code) {
                    currentSelection = null
                    updateDirectionButtonColors(directionButtons, null, normalColor, selectedColor)
                    updateCompassSelectionText(tvSelectedDirection, null)
                } else {
                    currentSelection = code
                    updateDirectionButtonColors(directionButtons, label, normalColor, selectedColor)
                    updateCompassSelectionText(tvSelectedDirection, code)
                }
            }
        }

        compassNeedleView.startSensors()

        btnCancel.setOnClickListener {
            compassNeedleView.stopSensors()
            onDirectionSelected(originalDirection)
            dialog.dismiss()
        }

        btnClear.setOnClickListener {
            currentSelection = null
            updateDirectionButtonColors(directionButtons, null, normalColor, selectedColor)
            updateCompassSelectionText(tvSelectedDirection, null)
        }

        btnOk.setOnClickListener {
            compassNeedleView.stopSensors()
            onDirectionSelected(currentSelection)
            dialog.dismiss()
        }

        dialog.setOnDismissListener {
            compassNeedleView.stopSensors()
        }

        PopupThemeHelper.configureGlassWindowOnly(dialog, useTransparentWindow = false)
        dialog.show()
        dialog.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.95).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        PopupThemeHelper.animateGlassEntrance(dialog.window?.decorView)
    }
}


