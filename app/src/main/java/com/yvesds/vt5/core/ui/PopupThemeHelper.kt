package com.yvesds.vt5.core.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.graphics.drawable.toDrawable
import androidx.core.graphics.toColorInt
import com.google.android.material.card.MaterialCardView
import com.yvesds.vt5.R

/**
 * Centrale styling voor alle VT5 popups en dialogen in het officiële VT5 Frosted Glass thema:
 * - Afgeronde donkere glaskaart (`#CC121A24`, `20dp` hoeken, `1.5dp` `#227CAF` cyaan-rand)
 * - Transparant venster met subtiele backdrop-dim (`0.55`) en hardware-versnelde Android 13+
 *   achtergrondblur (`FLAG_BLUR_BEHIND`, `blurBehindRadius = 28px`)
 * - Vloeiende 160 ms fade + scale-in entree-animatie
 * - Voorkomt dubbele omlijning wanneer een custom dialog-layout zelf al een `MaterialCardView` is.
 */
@Suppress("unused")
object PopupThemeHelper {

    private const val GLASS_DIM_AMOUNT = 0.55f
    private const val GLASS_BLUR_BEHIND_RADIUS_PX = 28
    private const val ENTRANCE_DURATION_MS = 160L
    private val BODY_TEXT_COLOR = "#DCE6EE".toColorInt()
    private val entranceInterpolator = DecelerateInterpolator()

    /**
     * Past het VT5 Frosted Glass thema toe op een reeds weergegeven [AlertDialog].
     * Oproep na `dialog.show()` of via `DialogStyler.apply(dialog)`.
     */
    fun apply(dialog: AlertDialog, @Suppress("UNUSED_PARAMETER") context: Context) {
        val hasStandaloneCard = hasStandaloneGlassCard(dialog)

        configureGlassWindowOnly(
            dialog = dialog,
            useTransparentWindow = hasStandaloneCard
        )

        if (!hasStandaloneCard) {
            // Standaard AlertDialog titel en bericht helder wit / ijswit
            dialog.findViewById<TextView>(androidx.appcompat.R.id.alertTitle)?.apply {
                setTextColor(Color.WHITE)
                setTypeface(typeface, Typeface.BOLD)
            }
            dialog.findViewById<TextView>(android.R.id.message)?.setTextColor(BODY_TEXT_COLOR)
        }

        animateGlassEntrance(dialog.window?.decorView)
    }

    /**
     * Past het VT5 Frosted Glass venster toe op een generieke [Dialog] (niet-AlertDialog).
     * Wanneer de root-inhoud al een `MaterialCardView` is, blijft het venster transparant zodat
     * er geen dubbele rand ontstaat.
     */
    fun applyDialogWindow(dialog: Dialog, @Suppress("UNUSED_PARAMETER") context: Context) {
        val contentRoot = dialog.findViewById<ViewGroup>(android.R.id.content)?.getChildAt(0)
        val hasOwnCard = contentRoot is MaterialCardView

        configureGlassWindowOnly(
            dialog = dialog,
            useTransparentWindow = hasOwnCard
        )
        animateGlassEntrance(contentRoot ?: dialog.window?.decorView)
    }

    /**
     * Configureert een glasmorfisch zwevend venster voor dialogen met een eigen [MaterialCardView]
     * (zoals [ProgressDialogHelper] en [FloatingInfoDialog]).
     */
    fun applyGlassCardDialog(dialog: Dialog, card: View? = null) {
        configureGlassWindowOnly(dialog = dialog, useTransparentWindow = true)
        animateGlassEntrance(card)
    }

    /**
     * Stelt transparante/glasmorfische vensterachtergrond, dim en Android 13+ blur-behind in
     * (bij voorkeur vóór `dialog.show()` zodat er geen enkele on-geblurde frame verschijnt).
     */
    fun configureGlassWindowOnly(dialog: Dialog, useTransparentWindow: Boolean) {
        dialog.window?.let { window ->
            try {
                if (useTransparentWindow) {
                    window.setBackgroundDrawable(Color.TRANSPARENT.toDrawable())
                } else {
                    window.setBackgroundDrawableResource(R.drawable.bg_vt5_glass_dialog)
                }
                window.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                window.setDimAmount(GLASS_DIM_AMOUNT)
                window.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                val lp = window.attributes
                lp.blurBehindRadius = GLASS_BLUR_BEHIND_RADIUS_PX
                window.attributes = lp
            } catch (_: Exception) {
            }
        }
    }

    private fun hasStandaloneGlassCard(dialog: AlertDialog): Boolean {
        val customFrame = dialog.findViewById<FrameLayout>(androidx.appcompat.R.id.custom)
            ?: dialog.findViewById(android.R.id.custom)
            ?: return false
        if (customFrame.childCount == 0) return false
        return customFrame.getChildAt(0) is MaterialCardView
    }

    fun animateGlassEntrance(target: View?) {
        target ?: return
        target.animate().cancel()
        target.alpha = 0f
        target.scaleX = 0.94f
        target.scaleY = 0.94f
        target.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(ENTRANCE_DURATION_MS)
            .setInterpolator(entranceInterpolator)
            .start()
    }
}
