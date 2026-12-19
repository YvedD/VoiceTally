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

        val title = "Welkom bij de VoiceTally Proef-modus!"
        val htmlBody: Spanned = Html.fromHtml(
            """
            <b>Fijn dat u VoiceTally wilt uitproberen!</b><br/><br/>
            Dit is een speciale proef-modus om rustig te ontdekken hoe het tellen werkt op de <b>VoiceTally Testsite (telpost #5177)</b>.<br/><br/>
            <b>Hoe werkt het?</b><br/>
            <b>1. Nieuwe telling starten:</b> Druk op de knop <i>'Nieuwe Telling'</i>. De telpost staat al automatisch voor u gekozen.<br/>
            <b>2. Weerbericht:</b> Het weer (zoals wind en temperatuur) wordt via uw GPS automatisch voor u ingevuld op het scherm.<br/>
            <b>3. Vogels kiezen:</b> U komt <b>altijd</b> eerst in het Soortselectiescherm om de soorten aan te vinken die u verwacht te gaan zien.<br/>
            <b>4. Inspreken (Belangrijk!):</b> Spreek <b>ALTIJD</b> eerst de vogelnaam in en daarna het aantal, bijvoorbeeld <b><i>"merel drie"</i></b> of <b><i>"vink vijf"</i></b>.<br/>
            <font color='#D32F2F'><b>Let op:</b> <i>"drie merels"</i> zal NIET werken! Altijd eerst de vogelnaam, daarna het aantal.</font><br/><br/>
            <b>5. Systeem trainen (Gele teksten):</b> Zie je bovenaan in het gele tekstvak een gesproken woord dat niet direct juist herkend is? Tik eenvoudig op die <b>gele tekst</b>, kies het gesproken woord en koppel het direct aan de juiste vogelsoort. De app leert jouw stem en uitspraak dan meteen aan voor de toekomst!<br/><br/>
            <b>6. Goed om te weten (BSI / AI):</b><br/>
            De BSI (slimme AI-analyse) is in deze proef-modus bewust uitgeschakeld om uw testgegevens netjes gescheiden te houden van echte tellingen.
            """.trimIndent(),
            Html.FROM_HTML_MODE_LEGACY
        )

        FloatingInfoDialog.show(
            context = context,
            title = title,
            bodyText = htmlBody,
            headerDrawableResId = R.drawable.kraanvogels_bckgrnd,
            closeButtonText = "Begrepen",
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
