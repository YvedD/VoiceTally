package com.yvesds.vt5.features.telling

import android.app.Activity
import android.util.Log
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.yvesds.vt5.R
import com.yvesds.vt5.core.opslag.SaFStorageHelper
import com.yvesds.vt5.core.ui.DialogStyler
import com.yvesds.vt5.features.alias.AliasManager
import com.yvesds.vt5.features.serverdata.model.ServerDataCache
import com.yvesds.vt5.utils.TelpostDirectionLabelProvider
import kotlinx.coroutines.launch

/**
 * TellingDialogHelper: Manages dialog interactions for TellingScherm.
 * 
 * Responsibilities:
 * - Number input dialogs for tiles
 * - Suggestion bottom sheets
 * - Confirmation dialogs
 * - Dialog text styling for sunlight readability
 */
class TellingDialogHelper(
    private val activity: Activity,
    private val lifecycleOwner: LifecycleOwner,
    private val safHelper: SaFStorageHelper
) {
    companion object {
        private const val TAG = "TellingDialogHelper"
    }

    /**
     * Show number input dialog for a species tile.
     * Updated to allow entering two counts: main direction (boven) and return/opposite direction (onder).
     */
    fun showNumberInputDialog(
        position: Int,
        currentTiles: List<TellingScherm.SoortRow>,
        onCountUpdated: (String, Int, Int) -> Unit
    ) {
        val row = currentTiles.getOrNull(position) ?: return
        showNumberInputDialog(row, onCountUpdated)
    }

    fun showNumberInputDialog(
        row: TellingScherm.SoortRow,
        onCountUpdated: (String, Int, Int) -> Unit
    ) {

        val inflater = activity.layoutInflater
        val view = inflater.inflate(R.layout.dialog_number_input_dual, null)
        val etMain = view.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.et_main_count)
        val etReturn = view.findViewById<com.google.android.material.textfield.TextInputEditText>(R.id.et_return_count)
        val tvMainLabel = view.findViewById<TextView>(R.id.tv_main_direction_label)
        val tvReturnLabel = view.findViewById<TextView>(R.id.tv_return_direction_label)
        val tvCurrentTotal = view.findViewById<TextView>(R.id.tv_current_total)

        // Direction labels based on telpost + (telling) date/season
        lifecycleOwner.lifecycleScope.launch {
            try {
                val labels = TelpostDirectionLabelProvider.getForCurrentSession(activity)
                tvMainLabel.text = labels.mainText
                tvReturnLabel.text = labels.returnText
            } catch (_: Exception) {
                // fall back to defaults in layout
            }
        }

        // IMPORTANT UX: always start a new manual entry from 0/0 (avoid accidental double counting)
        etMain.setText("0")
        etReturn.setText("0")

        // Still show the current totals as information
        tvCurrentTotal.text = activity.getString(R.string.dialog_current_total, row.count)

        val dialog = AlertDialog.Builder(activity)
            .setTitle(activity.getString(R.string.dialog_enter_count, row.naam))
            .setView(view)
            .setPositiveButton(activity.getString(R.string.soort_btn_add)) { _, _ ->
                val mainRaw = etMain.text?.toString()?.trim() ?: "0"
                val returnRaw = etReturn.text?.toString()?.trim() ?: "0"
                val mainDelta = mainRaw.toIntOrNull() ?: 0
                val returnDelta = returnRaw.toIntOrNull() ?: 0
                if (mainDelta > 0 || returnDelta > 0) {
                    onCountUpdated(row.soortId, mainDelta, returnDelta)
                }
            }
            .setNegativeButton(activity.getString(R.string.dlg_cancel), null)
            .show()

        // Dialog styling: theme-first, plus a safe code fallback
        DialogStyler.apply(dialog)
    }

    /**
     * Show Add Alias dialog for partial/raw entries.
     * Updated to support multiple alias candidates from a single phrase.
     */
    fun showAddAliasDialog(
        aliasCandidates: List<String>,
        count: Int,
        availableSpecies: List<String>,
        onAliasAdded: (String, String, Int) -> Unit,
        fragmentManager: androidx.fragment.app.FragmentManager
    ) {
        val dialog = AddAliasDialog.newInstance(aliasCandidates, availableSpecies)
        
        dialog.listener = object : AddAliasDialog.AddAliasListener {
            override fun onAliasesAssigned(speciesId: String, aliasTexts: List<String>) {
                val rawCleanedTexts = aliasTexts.map { it.trim() }.filter { it.isNotBlank() }.distinct()
                if (rawCleanedTexts.isEmpty()) return

                val isReturnDir = speciesId == com.yvesds.vt5.features.alias.SPECIES_ID_DIR_RETURN
                val isLocalDir = speciesId == com.yvesds.vt5.features.alias.SPECIES_ID_DIR_LOCAL
                val cleanedTexts = if (isLocalDir) {
                    val forbidden = rawCleanedTexts.filter { com.yvesds.vt5.features.alias.isForbiddenLocalAlias(it) }
                    if (forbidden.isNotEmpty()) {
                        android.widget.Toast.makeText(
                            activity,
                            activity.getString(R.string.alias_local_forbidden_short_error),
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                    }
                    rawCleanedTexts.filterNot { com.yvesds.vt5.features.alias.isForbiddenLocalAlias(it) }
                } else {
                    rawCleanedTexts
                }
                if (cleanedTexts.isEmpty()) return

                lifecycleOwner.lifecycleScope.launch {
                    try {
                        val snapshot = ServerDataCache.getOrLoad(activity)
                        val canonical = when {
                            isReturnDir -> com.yvesds.vt5.features.alias.SPECIES_NAME_DIR_RETURN
                            isLocalDir -> com.yvesds.vt5.features.alias.SPECIES_NAME_DIR_LOCAL
                            else -> snapshot.speciesById[speciesId]?.soortnaam ?: cleanedTexts.first()
                        }
                        val tilename = when {
                            isReturnDir -> "Terug"
                            isLocalDir -> "Lokaal"
                            else -> snapshot.speciesById[speciesId]?.soortkey
                        }

                        if (cleanedTexts.size == 1) {
                            val singleAlias = cleanedTexts.first()
                            fun submitSingle(replaceConflict: Boolean) {
                                lifecycleOwner.lifecycleScope.launch {
                                    val result = AliasManager.addSingleUserAlias(
                                        context = activity,
                                        saf = safHelper,
                                        speciesId = speciesId,
                                        aliasText = singleAlias,
                                        canonical = canonical,
                                        tilename = tilename,
                                        replaceConflictIfUserOwned = replaceConflict
                                    )
                                    when (result) {
                                        is AliasManager.SingleAliasResult.Added -> {
                                            onAliasAdded(speciesId, canonical, count)
                                        }
                                        is AliasManager.SingleAliasResult.AlreadyExistsForSpecies -> {
                                            android.widget.Toast.makeText(
                                                activity,
                                                activity.getString(R.string.alias_studio_already_exists, result.existingText),
                                                android.widget.Toast.LENGTH_SHORT
                                            ).show()
                                        }
                                        is AliasManager.SingleAliasResult.ConflictWithOtherSpecies -> {
                                            if (result.ownerIsSeed) {
                                                val conflictDlg = AlertDialog.Builder(activity)
                                                    .setTitle(R.string.alias_studio_conflict_dialog_title)
                                                    .setMessage(
                                                        activity.getString(
                                                            R.string.alias_studio_conflict_seed_message,
                                                            result.existingText,
                                                            result.ownerSpeciesName
                                                        )
                                                    )
                                                    .setPositiveButton(R.string.sluiten, null)
                                                    .create()
                                                conflictDlg.show()
                                                DialogStyler.apply(conflictDlg)
                                            } else {
                                                val moveDlg = AlertDialog.Builder(activity)
                                                    .setTitle(R.string.alias_studio_conflict_dialog_title)
                                                    .setMessage(
                                                        activity.getString(
                                                            R.string.alias_studio_conflict_move_message,
                                                            singleAlias,
                                                            result.ownerSpeciesName,
                                                            canonical
                                                        )
                                                    )
                                                    .setNegativeButton(R.string.annuleer, null)
                                                    .setPositiveButton(R.string.alias_studio_conflict_confirm_move) { _, _ ->
                                                        submitSingle(replaceConflict = true)
                                                    }
                                                    .create()
                                                moveDlg.show()
                                                DialogStyler.apply(moveDlg)
                                            }
                                        }
                                        is AliasManager.SingleAliasResult.Invalid -> {
                                            android.widget.Toast.makeText(activity, result.reason, android.widget.Toast.LENGTH_SHORT).show()
                                        }
                                        is AliasManager.SingleAliasResult.Error -> {
                                            android.widget.Toast.makeText(
                                                activity,
                                                activity.getString(R.string.alias_beheer_save_failed) + " (${result.message})",
                                                android.widget.Toast.LENGTH_LONG
                                            ).show()
                                        }
                                    }
                                }
                            }
                            submitSingle(replaceConflict = false)
                        } else {
                            fun submitBatch(replaceConflict: Boolean) {
                                lifecycleOwner.lifecycleScope.launch {
                                    val result = AliasManager.addMultipleUserAliases(
                                        context = activity,
                                        saf = safHelper,
                                        speciesId = speciesId,
                                        aliasTexts = cleanedTexts,
                                        canonical = canonical,
                                        tilename = tilename,
                                        replaceConflictIfUserOwned = replaceConflict
                                    )
                                    when (result) {
                                        is AliasManager.BatchAddAliasesResult.Completed -> {
                                            onAliasAdded(speciesId, canonical, count)
                                            if (result.skippedUserConflicts.isNotEmpty() && !replaceConflict) {
                                                val moveDlg = AlertDialog.Builder(activity)
                                                    .setTitle(R.string.alias_studio_conflict_dialog_title)
                                                    .setMessage(
                                                        activity.getString(
                                                            R.string.alias_studio_conflict_batch_move_message,
                                                            result.skippedUserConflicts.joinToString("\n• ", prefix = "• "),
                                                            canonical
                                                        )
                                                    )
                                                    .setNegativeButton(R.string.annuleer, null)
                                                    .setPositiveButton(R.string.alias_studio_conflict_confirm_move) { _, _ ->
                                                        submitBatch(replaceConflict = true)
                                                    }
                                                    .create()
                                                moveDlg.show()
                                                DialogStyler.apply(moveDlg)
                                            }
                                        }
                                        is AliasManager.BatchAddAliasesResult.NothingToAdd -> {
                                            if (result.skippedUserConflicts.isNotEmpty() && !replaceConflict) {
                                                val moveDlg = AlertDialog.Builder(activity)
                                                    .setTitle(R.string.alias_studio_conflict_dialog_title)
                                                    .setMessage(
                                                        activity.getString(
                                                            R.string.alias_studio_conflict_batch_move_message,
                                                            result.skippedUserConflicts.joinToString("\n• ", prefix = "• "),
                                                            canonical
                                                        )
                                                    )
                                                    .setNegativeButton(R.string.annuleer, null)
                                                    .setPositiveButton(R.string.alias_studio_conflict_confirm_move) { _, _ ->
                                                        submitBatch(replaceConflict = true)
                                                    }
                                                    .create()
                                                moveDlg.show()
                                                DialogStyler.apply(moveDlg)
                                            } else {
                                                android.widget.Toast.makeText(activity, result.reason, android.widget.Toast.LENGTH_SHORT).show()
                                            }
                                        }
                                        is AliasManager.BatchAddAliasesResult.Error -> {
                                            android.widget.Toast.makeText(
                                                activity,
                                                activity.getString(R.string.alias_beheer_save_failed) + " (${result.message})",
                                                android.widget.Toast.LENGTH_LONG
                                            ).show()
                                        }
                                    }
                                }
                            }
                            submitBatch(replaceConflict = false)
                        }
                    } catch (ex: Exception) {
                        Log.w(TAG, "Failed to add alias(es): ${ex.message}", ex)
                    }
                }
            }
        }
        
        dialog.show(fragmentManager, "addAlias")
    }
}
