package com.yvesds.vt5.features.metadata.helpers

import android.app.DatePickerDialog
import android.content.Context
import android.util.Log
import android.view.ContextThemeWrapper
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.NumberPicker
import androidx.appcompat.app.AlertDialog
import androidx.core.content.edit
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.yvesds.vt5.R
import com.yvesds.vt5.VT5App
import com.yvesds.vt5.core.opslag.AppDataStore
import com.yvesds.vt5.core.ui.DialogStyler
import com.yvesds.vt5.core.ui.PopupThemeHelper
import com.yvesds.vt5.databinding.SchermMetadataBinding
import com.yvesds.vt5.features.opstart.helpers.ServerAuthenticationManager
import com.yvesds.vt5.features.serverdata.model.CodeItemSlim
import com.yvesds.vt5.features.serverdata.model.DataSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * Immutable snapshot van alle formulierwaarden, vastgelegd op Dispatchers.Main
 * zodat [TellingStarter] thread-safe kan werken op Dispatchers.IO.
 */
data class MetadataFormSnapshot(
    val begintijdEpochSec: Long,
    val windrichtingLabel: String,
    val windkrachtBft: String,
    val temperatuurC: String,
    val bewolkingAchtsten: String,
    val neerslagCode: String,
    val zichtMeters: String,
    val typetellingCode: String,
    val tellers: String,
    val weerOpmerking: String,
    val opmerkingen: String,
    val luchtdrukHpaRaw: String
)

/**
 * MetadataFormManager: Manages form field initialization and user interactions.
 *
 * Responsibilities:
 * - Initialize date/time pickers (styled with VT5 Frosted Glass)
 * - Bind glass dropdown menus (telpost, weather fields)
 * - Manage form field state and thread-safe snapshots
 * - Handle date/time picker dialogs
 */
class MetadataFormManager(
    private val context: Context,
    private val binding: SchermMetadataBinding,
    private val scope: CoroutineScope
) {

    companion object {
        private const val TAG = "MetadataFormManager"
    }

    // Form state
    var gekozenTelpostId: String? = null
    var gekozenBewolking: String? = null
    var gekozenWindkracht: String? = null
    var gekozenWindrichtingCode: String? = null
    var gekozenNeerslagCode: String? = null
    var gekozenTypeTellingCode: String? = null
    var startEpochSec: Long = System.currentTimeMillis() / 1000L

    // Track if auto-save is already setup to prevent duplicate listeners
    private var isTellersAutoSaveSetup = false

    /**
     * Initialize date and time pickers.
     */
    fun initDateTimePickers() {
        binding.etDatum.setOnClickListener { openDatePicker() }
        binding.etTijd.setOnClickListener { openTimeSpinnerDialog() }
    }

    /**
     * Prefill current date and time in the form.
     */
    fun prefillCurrentDateTime() {
        val cal = Calendar.getInstance()
        val dateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
        val timeFmt = SimpleDateFormat("HH:mm", Locale.getDefault())
        binding.etDatum.setText(dateFmt.format(cal.time))
        binding.etTijd.setText(timeFmt.format(cal.time))
        startEpochSec = System.currentTimeMillis() / 1000L
    }

    /**
     * Prefill the Tellers field with user's fullname.
     *
     * Strategy:
     * 1. Primary: Use SharedPreferences (fast, always available)
     * 2. Fallback: Use DataSnapshot.currentUser (requires file I/O)
     * 3. Setup OnFocusChangeListener to save manual edits to SharedPreferences
     */
    fun prefillTellersFromSnapshot(snapshot: DataSnapshot) {
        val currentText = binding.etTellers.text?.toString()?.trim().orEmpty()
        if (currentText.isEmpty()) {
            val fullnameFromPrefs = VT5App.prefs()
                .getString(ServerAuthenticationManager.PREF_USER_FULLNAME, null)

            val fullname = if (!fullnameFromPrefs.isNullOrBlank()) {
                fullnameFromPrefs
            } else {
                snapshot.currentUser?.fullname
            }

            if (!fullname.isNullOrBlank()) {
                binding.etTellers.setText(fullname)
            }
        }

        setupTellersAutoSave()
    }

    /**
     * Slaat de huidige waarde van het Teller(s)-veld direct op in SharedPreferences.
     * Wordt zowel bij focusverlies als vlak vóór het starten van de telling aangeroepen.
     */
    fun persistTellersNow() {
        val newText = binding.etTellers.text?.toString()?.trim().orEmpty()
        VT5App.prefs().edit {
            putString(ServerAuthenticationManager.PREF_USER_FULLNAME, newText.ifEmpty { null })
        }
    }

    private fun setupTellersAutoSave() {
        if (isTellersAutoSaveSetup) return

        binding.etTellers.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus) {
                persistTellersNow()
            }
        }

        isTellersAutoSaveSetup = true
    }

    /**
     * Bind een glasmorfische dropdown-lijst op een [MaterialAutoCompleteTextView].
     */
    private fun bindGlassDropdown(
        view: MaterialAutoCompleteTextView,
        items: List<String>,
        onSelected: (Int) -> Unit
    ) {
        val adapter = ArrayAdapter(context, R.layout.item_vt5_glass_dropdown, items)
        view.setDropDownBackgroundResource(R.drawable.bg_vt5_glass_dropdown)
        view.setAdapter(adapter)
        view.setOnItemClickListener { _, _, pos, _ ->
            if (pos in items.indices) {
                onSelected(pos)
            }
        }
    }

    /**
     * Bind telpost dropdown with site data.
     */
    fun bindTelpostDropdown(snapshot: DataSnapshot) {
        val sites = snapshot.sitesById.values
            .sortedBy { it.telpostnaam.lowercase(Locale.getDefault()) }

        val labels = sites.map { it.telpostnaam }
        val ids = sites.map { it.telpostid }

        bindGlassDropdown(binding.acTelpost, labels) { pos ->
            gekozenTelpostId = ids[pos]
            binding.tilTelpost.error = null
        }

        if (gekozenTelpostId.isNullOrBlank()) {
            scope.launch {
                val effectiveId = AppDataStore.getEffectiveTelpostForToday(context)
                if (!effectiveId.isNullOrBlank()) {
                    val idx = ids.indexOf(effectiveId)
                    if (idx >= 0) {
                        gekozenTelpostId = effectiveId
                        binding.tilTelpost.error = null
                        binding.acTelpost.setText(labels[idx], false)
                    }
                }
            }
        }
    }

    /**
     * Bind weather-related dropdowns (wind, cloud, rain, type).
     */
    fun bindWeatherDropdowns(snapshot: DataSnapshot) {
        // WINDRICHTING (veld == "wind")
        runCatching {
            val windCodes = getCodesForField(snapshot, "wind")
            val labels = windCodes.map { it.text }
            val values = windCodes.map { it.value }
            bindGlassDropdown(binding.acWindrichting, labels) { pos ->
                gekozenWindrichtingCode = values[pos]
            }
        }

        // BEWOLKING 0/8..8/8 → "0".."8"
        val cloudDisplays = (0..8).map { "$it/8" }
        val cloudValues = (0..8).map { it.toString() }
        bindGlassDropdown(binding.acBewolking, cloudDisplays) { pos ->
            gekozenBewolking = cloudValues[pos]
        }

        // WINDKRACHT <1bf, 1..12bf → "0".."12"
        val windForceDisplays = buildList { add("<1bf"); addAll((1..12).map { "${it}bf" }) }
        val windForceValues = buildList { add("0"); addAll((1..12).map { it.toString() }) }
        bindGlassDropdown(binding.acWindkracht, windForceDisplays) { pos ->
            gekozenWindkracht = windForceValues[pos]
        }

        // NEERSLAG (veld == "neerslag")
        runCatching {
            val rainCodes = getCodesForField(snapshot, "neerslag")
            val labels = rainCodes.map { it.text }
            val values = rainCodes.map { it.value }
            bindGlassDropdown(binding.acNeerslag, labels) { pos ->
                gekozenNeerslagCode = values[pos]
            }
        }

        // TYPE TELLING (veld == "typetelling_trek") met filters op tekstkey
        runCatching {
            val all = getCodesForField(snapshot, "typetelling_trek")
            val filtered = all.filterNot { c ->
                val key = c.key ?: ""
                key.contains("_sound") ||
                    key.contains("_ringen") ||
                    key.startsWith("samplingrate_") ||
                    key.startsWith("gain_") ||
                    key.startsWith("verstoring_")
            }
            val labels = filtered.map { it.text }
            val values = filtered.map { it.value }
            bindGlassDropdown(binding.acTypeTelling, labels) { pos ->
                gekozenTypeTellingCode = values[pos]
            }

            if (gekozenTypeTellingCode.isNullOrBlank()) {
                scope.launch {
                    val defaultCode = AppDataStore.getDefaultTypeTelling(context)
                    if (!defaultCode.isNullOrBlank()) {
                        val idx = values.indexOf(defaultCode)
                        if (idx >= 0) {
                            gekozenTypeTellingCode = defaultCode
                            binding.acTypeTelling.setText(labels[idx], false)
                        }
                    }
                }
            }
        }
    }

    /**
     * Maakt een thread-safe snapshot van alle huidige formulierwaarden (aanroepen op Dispatchers.Main).
     */
    fun captureSnapshot(): MetadataFormSnapshot {
        val windrichtingForServer = gekozenWindrichtingCode?.takeIf { it.isNotBlank() }
            ?: binding.acWindrichting.text?.toString()?.takeIf { it.isNotBlank() }
            ?: ""

        return MetadataFormSnapshot(
            begintijdEpochSec = computeBeginEpochSec(),
            windrichtingLabel = windrichtingForServer,
            windkrachtBft = gekozenWindkracht ?: "",
            temperatuurC = binding.etTemperatuur.text?.toString()?.trim().orEmpty(),
            bewolkingAchtsten = gekozenBewolking ?: "",
            neerslagCode = gekozenNeerslagCode ?: "",
            zichtMeters = binding.etZicht.text?.toString()?.trim().orEmpty(),
            typetellingCode = gekozenTypeTellingCode ?: "",
            tellers = getTellers(),
            weerOpmerking = binding.etWeerOpmerking.text?.toString()?.trim().orEmpty(),
            opmerkingen = getOpmerkingen(),
            luchtdrukHpaRaw = binding.etLuchtdruk.text?.toString()?.trim().orEmpty()
        )
    }

    /**
     * Compute begin epoch seconds from UI date+time inputs.
     * Falls back to startEpochSec if parse fails.
     */
    fun computeBeginEpochSec(): Long {
        runCatching {
            val dateStr = binding.etDatum.text?.toString()?.trim().orEmpty()
            val timeStr = binding.etTijd.text?.toString()?.trim().orEmpty()
            if (dateStr.isBlank() || timeStr.isBlank()) return startEpochSec

            val dt = "$dateStr $timeStr"
            val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
            val parsed = sdf.parse(dt) ?: return startEpochSec
            return parsed.time / 1000L
        }.onFailure {
            Log.w(TAG, "computeBeginEpochSec failed: ${it.message}")
        }
        return startEpochSec
    }

    private fun openDatePicker() {
        val cal = Calendar.getInstance()
        runCatching {
            val parts = binding.etDatum.text?.toString()?.split("-") ?: emptyList()
            if (parts.size == 3) {
                cal.set(Calendar.YEAR, parts[0].toInt())
                cal.set(Calendar.MONTH, parts[1].toInt() - 1)
                cal.set(Calendar.DAY_OF_MONTH, parts[2].toInt())
            }
        }

        val dialog = DatePickerDialog(
            context,
            R.style.Theme_VT5_GlassDatePicker,
            { _, y, m, d ->
                val mm = (m + 1).toString().padStart(2, '0')
                val dd = d.toString().padStart(2, '0')
                binding.etDatum.setText("$y-$mm-$dd")
                startEpochSec = computeBeginEpochSec()
            },
            cal.get(Calendar.YEAR),
            cal.get(Calendar.MONTH),
            cal.get(Calendar.DAY_OF_MONTH)
        )
        PopupThemeHelper.configureGlassWindowOnly(dialog, useTransparentWindow = false)
        dialog.show()
        PopupThemeHelper.animateGlassEntrance(dialog.window?.decorView)
    }

    private fun openTimeSpinnerDialog() {
        val cal = Calendar.getInstance()
        var startHour = cal.get(Calendar.HOUR_OF_DAY)
        var startMinute = cal.get(Calendar.MINUTE)

        // Neem huidige waarde uit etTijd over (belangrijk voor vervolgtellingen!)
        runCatching {
            val parts = binding.etTijd.text?.toString()?.trim()?.split(":") ?: emptyList()
            if (parts.size == 2) {
                val h = parts[0].toIntOrNull()
                val m = parts[1].toIntOrNull()
                if (h != null && h in 0..23 && m != null && m in 0..59) {
                    startHour = h
                    startMinute = m
                }
            }
        }

        val pickerCtx = ContextThemeWrapper(context, R.style.Theme_VT5_NumberPicker)

        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(24, 16, 24, 8)
        }

        val hourPicker = NumberPicker(pickerCtx).apply {
            minValue = 0
            maxValue = 23
            value = startHour
            wrapSelectorWheel = true
        }
        val minutePicker = NumberPicker(pickerCtx).apply {
            minValue = 0
            maxValue = 59
            value = startMinute
            wrapSelectorWheel = true
            setFormatter { v -> v.toString().padStart(2, '0') }
        }

        var lastMinute = startMinute
        minutePicker.setOnValueChangedListener { _, _, newVal ->
            if (newVal == 0 && lastMinute == 59) {
                hourPicker.value = (hourPicker.value + 1) % 24
            } else if (newVal == 59 && lastMinute == 0) {
                hourPicker.value = if (hourPicker.value == 0) 23 else hourPicker.value - 1
            }
            lastMinute = newVal
        }

        row.addView(hourPicker, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(minutePicker, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val dlg = AlertDialog.Builder(context)
            .setTitle(context.getString(R.string.metadata_dialog_time_title))
            .setView(row)
            .setPositiveButton(context.getString(R.string.dlg_ok)) { _, _ ->
                val hh = hourPicker.value.toString().padStart(2, '0')
                val mm = minutePicker.value.toString().padStart(2, '0')
                binding.etTijd.setText("$hh:$mm")
                startEpochSec = computeBeginEpochSec()
            }
            .setNegativeButton(context.getString(R.string.annuleer), null)
            .create()

        dlg.setOnShowListener {
            DialogStyler.apply(dlg)
        }
        dlg.show()
    }

    private fun getCodesForField(snapshot: DataSnapshot, field: String): List<CodeItemSlim> {
        val items = snapshot.codesByCategory[field].orEmpty()
        return items.sortedBy { it.text.lowercase(Locale.getDefault()) }
    }

    /**
     * Get the Tellers field value from UI.
     */
    fun getTellers(): String {
        return binding.etTellers.text?.toString()?.trim().orEmpty()
    }

    /**
     * Get the Opmerkingen field value from UI.
     */
    fun getOpmerkingen(): String {
        return binding.etOpmerkingen.text?.toString()?.trim().orEmpty()
    }
}
