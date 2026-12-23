package com.yvesds.vt5.core.ui

import android.content.Context
import android.text.Html
import android.text.Spanned
import androidx.core.content.edit
import com.yvesds.vt5.R
import com.yvesds.vt5.core.secure.CredentialsStore

/**
 * DemoOnboardingManager - Zwevend informatiescherm voor nieuwe gebruikers in Demo-modus.
 *
 * Ontworpen voor maximale toegankelijkheid en eenvoudige taal.
 */
object DemoOnboardingManager {

    private const val PREFS_NAME = "vt5_prefs"
    private const val KEY_DEMO_INFO_SHOWN = "pref_demo_info_shown"

    fun hasSeenDemoInfo(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_DEMO_INFO_SHOWN, false)
    }

    fun setSeenDemoInfo(context: Context, seen: Boolean) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit { putBoolean(KEY_DEMO_INFO_SHOWN, seen) }
    }

    /**
     * Toon het zwevende uitlegscherm voor de demo-modus.
     */
    fun showDemoInfoDialog(
        context: Context,
        forceShow: Boolean = false,
        onClose: (() -> Unit)? = null
    ) {
        val creds = CredentialsStore(context)
        if (!creds.isDemoAccount() && !forceShow) {
            onClose?.invoke()
            return
        }

        if (!forceShow && hasSeenDemoInfo(context)) {
            onClose?.invoke()
            return
        }

        val title = context.getString(R.string.demo_onboarding_title)
        val htmlBody: Spanned = Html.fromHtml(
            context.getString(R.string.demo_onboarding_html_body),
            Html.FROM_HTML_MODE_LEGACY
        )

        FloatingInfoDialog.show(
            context = context,
            title = title,
            bodyText = htmlBody,
            headerDrawableResId = R.drawable.kraanvogels_bckgrnd,
            closeButtonText = context.getString(R.string.common_understood),
            showDontShowAgainOption = true,
            onDontShowAgainChecked = { checked ->
                if (checked) {
                    setSeenDemoInfo(context, true)
                }
            },
            onClose = {
                onClose?.invoke()
            }
        )
    }
}
