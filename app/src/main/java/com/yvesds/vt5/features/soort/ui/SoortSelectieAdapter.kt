package com.yvesds.vt5.features.soort.ui

import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.yvesds.vt5.R
import com.yvesds.vt5.databinding.RijSoortSuggestieBinding

/**
 * Glasmorfische suggestie-adapter voor directe zoekresultaten (incl. Wereldlijst- en Actief-badge).
 * Gebruikt bindingAdapterPosition in de kliklistener om stale-position bugs te voorkomen.
 */
class SoortSelectieAdapter(
    private val isSelected: (String) -> Boolean,
    private val isAlreadyActive: (String) -> Boolean,
    private val onToggle: (id: String, checked: Boolean, position: Int) -> Unit
) : ListAdapter<SoortSelectieAdapter.SuggestionRow, SoortSelectieAdapter.VH>(Diff) {

    data class SuggestionRow(
        val row: SoortSelectieScherm.Row,
        val isWorldSpecies: Boolean
    )

    companion object {
        const val PAYLOAD_SELECTION = "selection"
    }

    private var colorsLoaded = false
    private var worldBadgeTextColor = 0
    private var activeBadgeTextColor = 0

    init {
        setHasStableIds(true)
    }

    object Diff : DiffUtil.ItemCallback<SuggestionRow>() {
        override fun areItemsTheSame(oldItem: SuggestionRow, newItem: SuggestionRow): Boolean =
            oldItem.row.soortId == newItem.row.soortId

        override fun areContentsTheSame(oldItem: SuggestionRow, newItem: SuggestionRow): Boolean =
            oldItem.row.soortId == newItem.row.soortId &&
                oldItem.row.naam == newItem.row.naam &&
                oldItem.isWorldSpecies == newItem.isWorldSpecies
    }

    class VH(val vb: RijSoortSuggestieBinding) : RecyclerView.ViewHolder(vb.root)

    override fun getItemId(position: Int): Long = getItem(position).row.soortId.hashCode().toLong()

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val context = parent.context
        if (!colorsLoaded) {
            worldBadgeTextColor = ContextCompat.getColor(context, R.color.vt5_orange)
            activeBadgeTextColor = ContextCompat.getColor(context, R.color.vt5_glass_cyan_bright)
            colorsLoaded = true
        }
        val vb = RijSoortSuggestieBinding.inflate(LayoutInflater.from(context), parent, false)
        val holder = VH(vb)
        vb.rowSuggestie.setOnClickListener {
            val pos = holder.bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) {
                val item = getItem(pos)
                val nextChecked = !isSelected(item.row.soortId)
                vb.rowSuggestie.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                onToggle(item.row.soortId, nextChecked, pos)
            }
        }
        return holder
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        bindFull(holder, getItem(position))
    }

    override fun onBindViewHolder(holder: VH, position: Int, payloads: MutableList<Any>) {
        if (payloads.isNotEmpty() && payloads.contains(PAYLOAD_SELECTION)) {
            applySelectionVisual(holder, isSelected(getItem(position).row.soortId))
        } else {
            bindFull(holder, getItem(position))
        }
    }

    private fun bindFull(holder: VH, item: SuggestionRow) {
        val id = item.row.soortId
        holder.vb.tvSoortNaam.text = item.row.naam

        val active = isAlreadyActive(id)
        when {
            active -> {
                holder.vb.tvSourceBadge.setText(R.string.soort_badge_active)
                holder.vb.tvSourceBadge.setTextColor(activeBadgeTextColor)
                holder.vb.tvSourceBadge.setBackgroundResource(R.drawable.bg_vt5_glass_badge)
                holder.vb.tvSourceBadge.visibility = View.VISIBLE
            }
            item.isWorldSpecies -> {
                holder.vb.tvSourceBadge.setText(R.string.soort_badge_world)
                holder.vb.tvSourceBadge.setTextColor(worldBadgeTextColor)
                holder.vb.tvSourceBadge.setBackgroundResource(R.drawable.bg_vt5_glass_badge_world)
                holder.vb.tvSourceBadge.visibility = View.VISIBLE
            }
            else -> {
                holder.vb.tvSourceBadge.visibility = View.GONE
            }
        }

        applySelectionVisual(holder, isSelected(id))
    }

    private fun applySelectionVisual(holder: VH, checked: Boolean) {
        if (checked) {
            holder.vb.tvCheckIndicator.setBackgroundResource(R.drawable.bg_vt5_check_checked)
            holder.vb.tvCheckIndicator.text = "✓"
        } else {
            holder.vb.tvCheckIndicator.setBackgroundResource(R.drawable.bg_vt5_check_unchecked)
            holder.vb.tvCheckIndicator.text = ""
        }
    }
}
