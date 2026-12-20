package com.yvesds.vt5.core.ui

import android.content.Context
import androidx.core.content.ContextCompat
import androidx.core.graphics.toColorInt
import com.yvesds.vt5.R

/**
 * Kleurenpaletten voor hoog-contrast selectie in Instellingen (spraaklog-kleuren & grafieklijnen).
 *
 * Opmerking: Popups en dialogen gebruiken nu uniform het VT5 Frosted Glass thema via
 * [PopupThemeHelper] en `ThemeOverlay.VT5.GlassAlertDialog` (geen aparte popup-kleurkeuze meer).
 */
object UiColorPrefs {

    data class ColorOption(val label: String, val argb: Int)

    private val fallbackTextOptions: List<ColorOption> = listOf(
        ColorOption("Wit", "#FFFFFF".toColorInt()),
        ColorOption("Lichtgrijs", "#E0E0E0".toColorInt()),
        ColorOption("Zwart", "#000000".toColorInt()),
        ColorOption("Donkergrijs", "#222222".toColorInt()),
        ColorOption("Felgeel", "#FFFF00".toColorInt()),
        ColorOption("Geel", "#FFEB3B".toColorInt()),
        ColorOption("Cyaan", "#00BCD4".toColorInt()),
        ColorOption("Oranje", "#FF9800".toColorInt()),
        ColorOption("Felgroen", "#00FF00".toColorInt()),
        ColorOption("Felrood", "#FF0000".toColorInt()),
        ColorOption("Felblauw", "#00A2FF".toColorInt()),
        ColorOption("Magenta", "#FF00FF".toColorInt()),
    )

    /** Resource-defined kleurpresets uit `res/values/popup_colors.xml` voor spraaklog & grafieken. */
    fun getTextOptions(context: Context): List<ColorOption> {
        return runCatching {
            val labels = context.resources.getStringArray(R.array.popup_text_labels)
            val colorResIds = context.resources.getIntArray(R.array.popup_text_colors)
            labels.indices.map { idx ->
                val label = labels[idx]
                val resId = colorResIds.getOrNull(idx) ?: error("Missing text preset resId for index $idx")
                ColorOption(label, ContextCompat.getColor(context, resId))
            }
        }.getOrElse {
            fallbackTextOptions
        }
    }
}
