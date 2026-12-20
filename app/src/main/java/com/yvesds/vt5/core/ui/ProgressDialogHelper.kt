package com.yvesds.vt5.core.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.view.Window
import androidx.annotation.StringRes
import androidx.core.graphics.drawable.toDrawable
import com.yvesds.vt5.databinding.DialogProgressBinding
import java.util.WeakHashMap

/**
 * Helper klasse voor een consistente VT5 Frosted Glass progress-dialoog doorheen de app.
 *
 * Gebruik:
 * - `val progressDialog = ProgressDialogHelper.show(context, "Bezig met laden...")`
 * - `val progressDialog = ProgressDialogHelper.show(context, R.string.msg, titleResId = R.string.title)`
 * - `ProgressDialogHelper.updateMessage(progressDialog, "Stap 2...")`
 * - `ProgressDialogHelper.dismissSafely(progressDialog)`
 */
object ProgressDialogHelper {

    private val dialogBindings = WeakHashMap<Dialog, DialogProgressBinding>()

    /**
     * Toont een VT5 glasmorfische progress-dialoog met de opgegeven tekst en optionele titel.
     */
    @JvmOverloads
    fun show(context: Context, message: String, title: String? = null): Dialog {
        val binding = DialogProgressBinding.inflate(LayoutInflater.from(context))

        val dialog = Dialog(context).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            window?.setBackgroundDrawable(Color.TRANSPARENT.toDrawable())
            setCancelable(false)
            setContentView(binding.root)
            setOnDismissListener { dialogBindings.remove(this) }
        }

        dialogBindings[dialog] = binding

        if (!title.isNullOrBlank()) {
            binding.tvTitle.text = title
            binding.tvTitle.visibility = View.VISIBLE
        } else {
            binding.tvTitle.visibility = View.GONE
        }
        binding.tvMessage.text = message

        PopupThemeHelper.configureGlassWindowOnly(dialog, useTransparentWindow = true)
        dialog.show()
        PopupThemeHelper.animateGlassEntrance(binding.cardProgress)

        return dialog
    }

    /**
     * Toont een VT5 glasmorfische progress-dialoog met string resources.
     */
    @JvmOverloads
    fun show(
        context: Context,
        @StringRes messageResId: Int,
        @StringRes titleResId: Int = 0
    ): Dialog {
        val title = if (titleResId != 0) context.getString(titleResId) else null
        return show(context, context.getString(messageResId), title)
    }

    /**
     * Update de boodschap in een bestaande dialog.
     */
    fun updateMessage(dialog: Dialog, message: String) {
        dialogBindings[dialog]?.tvMessage?.text = message
    }

    /**
     * Sluit een progress dialog veilig zonder WindowLeaked / IllegalArgumentException
     * wanneer de onderliggende Activity al bezig is met afsluiten.
     */
    fun dismissSafely(dialog: Dialog?) {
        if (dialog == null) return
        try {
            if (dialog.isShowing) {
                dialog.dismiss()
            }
        } catch (_: Exception) {
            // Best-effort: Activity kan al vernietigd zijn
        } finally {
            dialogBindings.remove(dialog)
        }
    }

    /**
     * Voert een suspend functie uit met een progress dialog getoond.
     */
    suspend inline fun <T> withProgress(
        context: Context,
        message: String,
        title: String? = null,
        crossinline block: suspend () -> T
    ): T {
        val dialog = show(context, message, title)
        return try {
            block()
        } finally {
            dismissSafely(dialog)
        }
    }

    /**
     * Voert een suspend functie uit met een progress dialog getoond.
     */
    @Suppress("unused")
    suspend inline fun <T> withProgress(
        context: Context,
        @StringRes messageResId: Int,
        @StringRes titleResId: Int = 0,
        crossinline block: suspend () -> T
    ): T {
        val title = if (titleResId != 0) context.getString(titleResId) else null
        return withProgress(context, context.getString(messageResId), title, block)
    }
}