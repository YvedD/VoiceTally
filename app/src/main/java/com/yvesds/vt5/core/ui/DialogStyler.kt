package com.yvesds.vt5.core.ui

import androidx.appcompat.app.AlertDialog

/**
 * Centrale plek om pop-updialogen (AlertDialog) consistent in de VT5 Frosted Glass huisstijl
 * te stylen. Delegeert aan [PopupThemeHelper].
 */
object DialogStyler {

    fun apply(dialog: AlertDialog) {
        PopupThemeHelper.apply(dialog, dialog.context)
    }
}
