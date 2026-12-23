package com.yvesds.vt5.features.telling

import android.app.Dialog
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.View
import android.widget.ArrayAdapter
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.fragment.app.DialogFragment
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.yvesds.vt5.R
import com.yvesds.vt5.core.ui.DialogStyler
import com.yvesds.vt5.databinding.DialogAddAliasBinding

/**
 * Dialog to select one or multiple partials as chips and assign them to a species.
 * speciesFlat: list of "id||displayName"
 */
class AddAliasDialog : DialogFragment() {

    interface AddAliasListener {
        fun onAliasesAssigned(speciesId: String, aliasTexts: List<String>)
    }

    var listener: AddAliasListener? = null

    companion object {
        private const val ARG_PARTIALS = "arg_partials"
        private const val ARG_SPECIES = "arg_species"

        fun newInstance(partials: List<String>, speciesFlat: List<String>): AddAliasDialog {
            val d = AddAliasDialog()
            val b = Bundle()
            b.putStringArrayList(ARG_PARTIALS, ArrayList(partials))
            b.putStringArrayList(ARG_SPECIES, ArrayList(speciesFlat))
            d.arguments = b
            return d
        }
    }

    private lateinit var vb: DialogAddAliasBinding

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        vb = DialogAddAliasBinding.inflate(layoutInflater)

        val partials = arguments?.getStringArrayList(ARG_PARTIALS)
            ?.map { it.trim() }
            ?.filter { it.isNotBlank() }
            ?.distinctBy { it.lowercase() }
            ?: emptyList()
        val speciesFlat = arguments?.getStringArrayList(ARG_SPECIES) ?: arrayListOf()

        val selectedAliases = linkedSetOf<String>()
        val ctx = requireContext()
        val whiteColor = ContextCompat.getColor(ctx, R.color.vt5_white)
        val blueColor = ContextCompat.getColor(ctx, R.color.vt5_light_blue)
        val greenColor = ContextCompat.getColor(ctx, R.color.vt5_green)

        // Multi-select ChipGroup for partials
        if (partials.isNotEmpty()) {
            val chipGroup = ChipGroup(ctx).apply {
                isSingleSelection = false
                chipSpacingHorizontal = (6 * resources.displayMetrics.density).toInt()
                chipSpacingVertical = (6 * resources.displayMetrics.density).toInt()
            }

            fun styleChip(chip: Chip, checked: Boolean) {
                chip.chipBackgroundColor = ColorStateList.valueOf(
                    if (checked) 0xFF264E38.toInt() else 0xFF1E2B38.toInt()
                )
                chip.chipStrokeColor = ColorStateList.valueOf(if (checked) greenColor else blueColor)
                chip.chipStrokeWidth = if (checked) 3.5f else 2f
                chip.setTextColor(whiteColor)
            }

            partials.forEachIndexed { idx, p ->
                val isDefaultSelected = idx == partials.lastIndex
                if (isDefaultSelected) {
                    selectedAliases.add(p)
                }
                val chip = Chip(ctx).apply {
                    id = View.generateViewId()
                    text = p
                    isCheckable = true
                    isCheckedIconVisible = true
                    checkedIconTint = ColorStateList.valueOf(whiteColor)
                    isChecked = isDefaultSelected
                    styleChip(this, isDefaultSelected)
                    setOnCheckedChangeListener { _, checked ->
                        if (checked) {
                            selectedAliases.add(p)
                        } else {
                            selectedAliases.remove(p)
                        }
                        styleChip(this, checked)
                    }
                }
                chipGroup.addView(chip)
            }

            vb.containerPartials.removeAllViews()
            vb.containerPartials.addView(chipGroup)
        } else {
            vb.containerPartials.visibility = View.GONE
        }

        // Autocomplete species list
        val names = speciesFlat.map { it.substringAfter("||") }
        val adapter = ArrayAdapter(ctx, android.R.layout.simple_dropdown_item_1line, names)
        val act = vb.actSpecies

        act.setAdapter(adapter)
        act.threshold = 1

        val nameToId = HashMap<String, String>(names.size)
        speciesFlat.forEach {
            val id = it.substringBefore("||")
            val nm = it.substringAfter("||")
            nameToId[nm] = id
        }

        val dlg = AlertDialog.Builder(ctx)
            .setTitle(getString(R.string.alias_link_to_species))
            .setView(vb.root)
            .setPositiveButton(getString(R.string.soort_btn_add)) { _, _ ->
                val chosenName = act.text?.toString()?.trim().orEmpty()
                val chosenId = nameToId[chosenName]
                    ?: names.firstOrNull { it.equals(chosenName, ignoreCase = true) }?.let { nameToId[it] }

                val chosenAliases = selectedAliases.toList()
                if (chosenAliases.isNotEmpty() && !chosenId.isNullOrBlank()) {
                    listener?.onAliasesAssigned(chosenId, chosenAliases)
                }
            }
            .setNegativeButton(getString(R.string.dlg_cancel), null)
            .create()

        dlg.setOnShowListener {
            DialogStyler.apply(dlg)
        }

        return dlg
    }
}