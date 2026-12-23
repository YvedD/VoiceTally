package com.yvesds.vt5.core.database.ui

import android.app.DatePickerDialog
import android.content.Context
import android.view.ContextThemeWrapper
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.NumberPicker
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.yvesds.vt5.R
import com.yvesds.vt5.core.ui.DialogStyler
import com.yvesds.vt5.core.ui.PopupThemeHelper
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

data class CodeOption(
    val code: String,
    val label: String,
)

/**
 * Gedeelde VT5 Frosted Glass formulier- en picker-helpers voor de database-editors.
 */
object DatabaseEditorFormHelper {

    private val DATE_TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("dd-MM-yyyy HH:mm:ss")
    private val TIME_ONLY_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")

    val COMPASS_DIRECTIONS: List<CodeOption> = listOf(
        "N", "NNO", "NO", "ONO", "O", "OZO", "ZO", "ZZO",
        "Z", "ZZW", "ZW", "WZW", "W", "WNW", "NW", "NNW", "V",
    ).map { dir -> CodeOption(code = dir, label = dir) }

    fun formatEpochDisplay(raw: String?): String {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return ""
        val epoch = trimmed.toLongOrNull() ?: return trimmed
        if (epoch <= 0L) return ""
        return runCatching {
            Instant.ofEpochSecond(epoch).atZone(ZoneId.systemDefault()).format(DATE_TIME_FORMATTER)
        }.getOrDefault(trimmed)
    }

    fun formatTimeOnly(raw: String?): String {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return ""
        val epoch = trimmed.toLongOrNull() ?: return trimmed
        if (epoch <= 0L) return ""
        return runCatching {
            Instant.ofEpochSecond(epoch).atZone(ZoneId.systemDefault()).format(TIME_ONLY_FORMATTER)
        }.getOrDefault(trimmed)
    }

    /**
     * Kiest een datum (Theme.VT5.GlassDatePicker) gevolgd door uur/minuut/seconde (NumberPicker).
     */
    fun showDateTimePicker(
        context: Context,
        initialEpochSec: Long?,
        @StringRes titleResId: Int,
        onPicked: (Long) -> Unit,
    ) {
        val zone = ZoneId.systemDefault()
        val initialZdt = if (initialEpochSec != null && initialEpochSec > 0L) {
            Instant.ofEpochSecond(initialEpochSec).atZone(zone)
        } else {
            ZonedDateTime.now(zone)
        }

        val dateDialog = DatePickerDialog(
            context,
            R.style.Theme_VT5_GlassDatePicker,
            { _, year, monthZeroBased, dayOfMonth ->
                showTimeSecondsDialog(
                    context = context,
                    titleResId = titleResId,
                    year = year,
                    monthOneBased = monthZeroBased + 1,
                    dayOfMonth = dayOfMonth,
                    initialHour = initialZdt.hour,
                    initialMinute = initialZdt.minute,
                    initialSecond = initialZdt.second,
                    zone = zone,
                    onPicked = onPicked,
                )
            },
            initialZdt.year,
            initialZdt.monthValue - 1,
            initialZdt.dayOfMonth,
        )
        PopupThemeHelper.configureGlassWindowOnly(dateDialog, useTransparentWindow = false)
        dateDialog.show()
        PopupThemeHelper.animateGlassEntrance(dateDialog.window?.decorView)
    }

    private fun showTimeSecondsDialog(
        context: Context,
        @StringRes titleResId: Int,
        year: Int,
        monthOneBased: Int,
        dayOfMonth: Int,
        initialHour: Int,
        initialMinute: Int,
        initialSecond: Int,
        zone: ZoneId,
        onPicked: (Long) -> Unit,
    ) {
        val pickerCtx = ContextThemeWrapper(context, R.style.Theme_VT5_NumberPicker)
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(24, 16, 24, 8)
        }

        val hourPicker = NumberPicker(pickerCtx).apply {
            minValue = 0
            maxValue = 23
            value = initialHour.coerceIn(0, 23)
            wrapSelectorWheel = true
            setFormatter { v -> v.toString().padStart(2, '0') }
        }
        val minutePicker = NumberPicker(pickerCtx).apply {
            minValue = 0
            maxValue = 59
            value = initialMinute.coerceIn(0, 59)
            wrapSelectorWheel = true
            setFormatter { v -> v.toString().padStart(2, '0') }
        }
        val secondPicker = NumberPicker(pickerCtx).apply {
            minValue = 0
            maxValue = 59
            value = initialSecond.coerceIn(0, 59)
            wrapSelectorWheel = true
            setFormatter { v -> v.toString().padStart(2, '0') }
        }

        row.addView(hourPicker, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(minutePicker, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(secondPicker, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val dialog = AlertDialog.Builder(context)
            .setTitle(context.getString(titleResId))
            .setView(row)
            .setPositiveButton(context.getString(R.string.dlg_ok)) { _, _ ->
                val pickedZdt = ZonedDateTime.of(
                    year,
                    monthOneBased,
                    dayOfMonth,
                    hourPicker.value,
                    minutePicker.value,
                    secondPicker.value,
                    0,
                    zone,
                )
                onPicked(pickedZdt.toEpochSecond())
            }
            .setNegativeButton(context.getString(R.string.annuleer), null)
            .create()
        dialog.show()
        DialogStyler.apply(dialog)
    }

    /**
     * Bindt een VT5 Frosted Glass dropdown en behoudt onbekende/legacy servercodes intact.
     */
    fun bindCodeDropdown(
        context: Context,
        view: MaterialAutoCompleteTextView,
        options: List<CodeOption>,
        currentCode: String,
        allowBlank: Boolean = true,
        blankLabel: String = context.getString(R.string.db_detail_option_empty),
        onCodeSelected: (String) -> Unit,
    ) {
        val effectiveOptions = buildList {
            if (allowBlank) {
                add(CodeOption(code = "", label = blankLabel))
            }
            addAll(options)
        }
        val labels = effectiveOptions.map { it.label }
        val adapter = ArrayAdapter(context, R.layout.item_vt5_glass_dropdown, labels)
        view.setDropDownBackgroundResource(R.drawable.bg_vt5_glass_dropdown)
        view.setAdapter(adapter)

        val trimmedCode = currentCode.trim()
        val display = when {
            trimmedCode.isEmpty() -> ""
            else -> options.firstOrNull { it.code.equals(trimmedCode, ignoreCase = true) }?.label ?: trimmedCode
        }
        view.setText(display, false)

        view.setOnItemClickListener { _, _, position, _ ->
            val selectedLabel = adapter.getItem(position).orEmpty()
            val code = resolveCodeFromInput(selectedLabel, options, blankLabel)
            onCodeSelected(code)
            if (code.isEmpty()) {
                view.setText("", false)
            }
        }
    }

    fun resolveCodeFromInput(
        rawText: String,
        options: List<CodeOption>,
        blankLabel: String,
    ): String {
        val trimmed = rawText.trim()
        if (trimmed.isEmpty() || trimmed.equals(blankLabel, ignoreCase = true)) return ""
        return options.firstOrNull {
            it.label.equals(trimmed, ignoreCase = true) || it.code.equals(trimmed, ignoreCase = true)
        }?.code ?: trimmed
    }
}
