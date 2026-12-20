package com.yvesds.vt5.core.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.style.ForegroundColorSpan
import android.text.style.ImageSpan
import android.text.style.StyleSpan
import android.view.LayoutInflater
import android.view.View
import android.view.Window
import android.widget.ImageView
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.core.content.ContextCompat
import androidx.core.graphics.toColorInt
import com.google.android.material.button.MaterialButton
import com.yvesds.vt5.R

/**
 * FloatingInfoDialog - Herbruikbaar zwevend informatiescherm (Black-Box Component).
 *
 * Eigenschappen:
 * - Witte achtergrond (@color/floating_info_bg_color) met contrasterende rand
 * - 90% schermbreedte x 75% schermhoogte, verticaal en horizontaal gecentreerd
 * - Universeel inzetbaar met aangepaste teksten (incl. inline iconen via [buildBodyWithInlineIcons]),
 *   iconen en optionele achtergrondafbeeldingen.
 */
object FloatingInfoDialog {

    fun show(
        context: Context,
        title: CharSequence,
        bodyText: CharSequence,
        iconResId: Int? = R.drawable.ic_info_circle_exclamation,
        headerDrawableResId: Int? = R.drawable.kraanvogels_bckgrnd,
        bgDrawableResId: Int? = null,
        closeButtonText: CharSequence = "Sluiten",
        showDontShowAgainOption: Boolean = false,
        dontShowAgainText: CharSequence? = null,
        initialDontShowAgainChecked: Boolean = false,
        onDontShowAgainChecked: ((Boolean) -> Unit)? = null,
        onClose: (() -> Unit)? = null,
    ): Dialog {
        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val view = LayoutInflater.from(context).inflate(R.layout.dialog_floating_info, null)
        dialog.setContentView(view)

        // Bind UI Elementen uit de black-box layout
        val tvTitle = view.findViewById<TextView>(R.id.tvFloatingInfoTitle)
        val tvBody = view.findViewById<TextView>(R.id.tvFloatingInfoBody)
        val ivIcon = view.findViewById<ImageView>(R.id.ivFloatingInfoIcon)
        val ivHeader = view.findViewById<ImageView>(R.id.ivFloatingInfoHeader)
        val cardHeader = view.findViewById<View>(R.id.cardFloatingInfoHeader)
        val ivBg = view.findViewById<ImageView>(R.id.ivFloatingInfoBg)
        val btnClose = view.findViewById<MaterialButton>(R.id.btnFloatingInfoClose)
        val cbDontShow = view.findViewById<com.google.android.material.checkbox.MaterialCheckBox>(R.id.cbDontShowAgain)

        tvTitle.text = title
        tvBody.text = bodyText
        btnClose.text = closeButtonText

        if (showDontShowAgainOption && cbDontShow != null) {
            cbDontShow.visibility = View.VISIBLE
            if (!dontShowAgainText.isNullOrBlank()) {
                cbDontShow.text = dontShowAgainText
            }
            cbDontShow.isChecked = initialDontShowAgainChecked
        } else {
            cbDontShow?.visibility = View.GONE
        }

        if (iconResId != null) {
            ivIcon.setImageResource(iconResId)
            ivIcon.visibility = View.VISIBLE
        } else {
            ivIcon.visibility = View.GONE
        }

        if (headerDrawableResId != null) {
            ivHeader?.setImageResource(headerDrawableResId)
            cardHeader?.visibility = View.VISIBLE
        } else {
            cardHeader?.visibility = View.GONE
        }

        if (bgDrawableResId != null) {
            ivBg.setImageResource(bgDrawableResId)
            ivBg.visibility = View.VISIBLE
        } else {
            ivBg.visibility = View.GONE
        }

        btnClose.setOnClickListener {
            if (showDontShowAgainOption && cbDontShow != null) {
                val checked = cbDontShow.isChecked
                if (checked || initialDontShowAgainChecked) {
                    onDontShowAgainChecked?.invoke(checked)
                }
            }
            dialog.dismiss()
            onClose?.invoke()
        }

        // Maak venster achtergrond transparant + Android 13+ frosted blur-behind
        PopupThemeHelper.configureGlassWindowOnly(dialog, useTransparentWindow = true)

        // Stel afmetingen in: 90% breedte x 75% hoogte gecentreerd op het toestelscherm
        dialog.window?.let { window ->
            val displayMetrics = context.resources.displayMetrics
            val width = (displayMetrics.widthPixels * 0.90).toInt()
            val height = (displayMetrics.heightPixels * 0.75).toInt()
            window.setLayout(width, height)
            window.setGravity(android.view.Gravity.CENTER)
        }

        dialog.show()
        PopupThemeHelper.animateGlassEntrance(view.findViewById(R.id.cardFloatingInfo))
        return dialog
    }

    /**
     * Bouwt opgemaakte tekst voor het zwevende informatiescherm met echte app-iconen inline
     * (in een donker VT5-rondje zodat witte en gekleurde header-iconen perfect leesbaar blijven
     * op de witte achtergrond) en vetgedrukte, donkerblauwe tussenkopjes.
     */
    fun buildBodyWithInlineIcons(
        context: Context,
        rawText: String,
        iconTokens: Map<String, Int>,
        sectionHeadings: List<String> = emptyList(),
    ): CharSequence {
        val builder = SpannableStringBuilder(rawText)
        val headingColor = ContextCompat.getColor(context, R.color.floating_info_title_color)

        // 1. Vervang elke icon-placeholder door het daadwerkelijke icoon in een donker VT5-badgeje
        for ((token, drawableResId) in iconTokens) {
            var start = builder.indexOf(token)
            while (start >= 0) {
                val end = start + token.length
                val badge = createDarkBadgeIconDrawable(context, drawableResId)
                if (badge != null) {
                    builder.setSpan(
                        ImageSpan(badge, ImageSpan.ALIGN_CENTER),
                        start,
                        end,
                        Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                }
                start = builder.indexOf(token, startIndex = end)
            }
        }

        // 2. Markeer kopjes vet + donkerblauw voor snelle scanbaarheid
        for (heading in sectionHeadings) {
            val idx = builder.indexOf(heading)
            if (idx >= 0) {
                val end = idx + heading.length
                builder.setSpan(
                    StyleSpan(Typeface.BOLD),
                    idx,
                    end,
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                builder.setSpan(
                    ForegroundColorSpan(headingColor),
                    idx,
                    end,
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
        }

        return builder
    }

    private fun createDarkBadgeIconDrawable(
        context: Context,
        @DrawableRes drawableResId: Int,
    ): Drawable? {
        val icon = ContextCompat.getDrawable(context, drawableResId)?.mutate() ?: return null
        val density = context.resources.displayMetrics.density
        val badgeSizePx = (28f * density).toInt()
        val insetPx = (5f * density).toInt()
        val strokePx = (1.2f * density).toInt().coerceAtLeast(1)

        val circleBg = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor("#121A24".toColorInt())
            setStroke(strokePx, ContextCompat.getColor(context, R.color.vt5_glass_cyan_stroke))
        }

        return LayerDrawable(arrayOf(circleBg, icon)).apply {
            setLayerInset(1, insetPx, insetPx, insetPx, insetPx)
            setBounds(0, 0, badgeSizePx, badgeSizePx)
        }
    }
}
