package com.yvesds.vt5.features.soort.ui

import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.card.MaterialCardView
import com.yvesds.vt5.R
import com.yvesds.vt5.databinding.RijSoortRecenteBinding
import com.yvesds.vt5.databinding.RijSoortRecentsFooterBinding
import com.yvesds.vt5.databinding.RijSoortRecentsHeaderBinding
import com.yvesds.vt5.databinding.RijSoortSelectieBinding

/**
 * Glasmorfische sectioned adapter voor het hoofdgrid van [SoortSelectieScherm]:
 * - [RowUi.RecentsHeader]: sectietitel + "Alles" toggle voor recente soorten
 * - [RowUi.RecenteSpecies]: licht geaccentueerde glaskaarten voor recente soorten
 * - [RowUi.RecentsFooter]: scheidingslijn + "ALLE SOORTEN (N)" kop
 * - [RowUi.Species]: glasmorfische soortkaarten
 *
 * Gebruikt gecachede kleuren en bindingAdapterPosition voor 0-allocatie tap-updates zonder stale positions.
 */
class SoortSelectieSectionedAdapter(
    private val isSelected: (String) -> Boolean,
    private val isAlreadyActive: (String) -> Boolean,
    private val onToggleSpecies: (id: String, checked: Boolean, position: Int) -> Unit,
    private val onToggleAllRecents: (checked: Boolean) -> Unit
) : ListAdapter<SoortSelectieSectionedAdapter.RowUi, RecyclerView.ViewHolder>(Diff) {

    companion object {
        const val TYPE_SPECIES = 0
        const val TYPE_HEADER = 1
        const val TYPE_FOOTER = 2
        const val TYPE_RECENTE = 3
        const val PAYLOAD_SELECTION = "selection"
        const val PAYLOAD_HEADER_STATE = "header_state"
    }

    sealed interface RowUi {
        data class Species(val item: SoortSelectieScherm.Row) : RowUi
        data class RecenteSpecies(val item: SoortSelectieScherm.Row) : RowUi
        data class RecentsHeader(val recentsCount: Int, val allSelected: Boolean) : RowUi
        data class RecentsFooter(val remainingCount: Int) : RowUi
    }

    private var colorsLoaded = false
    private var defaultTileBg = 0
    private var recentTileBg = 0
    private var selectedTileBg = 0
    private var defaultStroke = 0
    private var recentStroke = 0
    private var selectedStroke = 0

    object Diff : DiffUtil.ItemCallback<RowUi>() {
        override fun areItemsTheSame(oldItem: RowUi, newItem: RowUi): Boolean {
            return when {
                oldItem is RowUi.Species && newItem is RowUi.Species ->
                    oldItem.item.soortId == newItem.item.soortId
                oldItem is RowUi.RecenteSpecies && newItem is RowUi.RecenteSpecies ->
                    oldItem.item.soortId == newItem.item.soortId
                oldItem is RowUi.RecentsHeader && newItem is RowUi.RecentsHeader -> true
                oldItem is RowUi.RecentsFooter && newItem is RowUi.RecentsFooter -> true
                else -> false
            }
        }

        override fun areContentsTheSame(oldItem: RowUi, newItem: RowUi): Boolean = when {
            oldItem is RowUi.Species && newItem is RowUi.Species ->
                oldItem.item.soortId == newItem.item.soortId && oldItem.item.naam == newItem.item.naam
            oldItem is RowUi.RecenteSpecies && newItem is RowUi.RecenteSpecies ->
                oldItem.item.soortId == newItem.item.soortId && oldItem.item.naam == newItem.item.naam
            oldItem is RowUi.RecentsHeader && newItem is RowUi.RecentsHeader ->
                oldItem.recentsCount == newItem.recentsCount && oldItem.allSelected == newItem.allSelected
            oldItem is RowUi.RecentsFooter && newItem is RowUi.RecentsFooter ->
                oldItem.remainingCount == newItem.remainingCount
            else -> false
        }

        override fun getChangePayload(oldItem: RowUi, newItem: RowUi): Any? {
            return when {
                oldItem is RowUi.RecentsHeader && newItem is RowUi.RecentsHeader &&
                    oldItem.allSelected != newItem.allSelected ->
                    PAYLOAD_HEADER_STATE
                else -> null
            }
        }
    }

    init {
        setHasStableIds(true)
    }

    override fun getItemId(position: Int): Long {
        return when (val row = getItem(position)) {
            is RowUi.Species -> row.item.soortId.hashCode().toLong()
            is RowUi.RecenteSpecies -> row.item.soortId.hashCode().toLong() + 1_000_000_000L
            is RowUi.RecentsHeader -> Long.MIN_VALUE + 1
            is RowUi.RecentsFooter -> Long.MIN_VALUE + 2
        }
    }

    override fun getItemViewType(position: Int): Int {
        return when (getItem(position)) {
            is RowUi.Species -> TYPE_SPECIES
            is RowUi.RecenteSpecies -> TYPE_RECENTE
            is RowUi.RecentsHeader -> TYPE_HEADER
            is RowUi.RecentsFooter -> TYPE_FOOTER
        }
    }

    class SpeciesVH(val vb: RijSoortSelectieBinding) : RecyclerView.ViewHolder(vb.root)
    class RecenteVH(val vb: RijSoortRecenteBinding) : RecyclerView.ViewHolder(vb.root)
    class HeaderVH(val vb: RijSoortRecentsHeaderBinding) : RecyclerView.ViewHolder(vb.root)
    class FooterVH(val vb: RijSoortRecentsFooterBinding) : RecyclerView.ViewHolder(vb.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val context = parent.context
        if (!colorsLoaded) {
            defaultTileBg = ContextCompat.getColor(context, R.color.vt5_glass_tile_bg)
            recentTileBg = ContextCompat.getColor(context, R.color.vt5_glass_tile_recent_bg)
            selectedTileBg = ContextCompat.getColor(context, R.color.vt5_glass_tile_selected_bg)
            defaultStroke = ContextCompat.getColor(context, R.color.vt5_glass_cyan_stroke)
            recentStroke = ContextCompat.getColor(context, R.color.vt5_glass_cyan_bright)
            selectedStroke = ContextCompat.getColor(context, R.color.vt5_green)
            colorsLoaded = true
        }

        val inflater = LayoutInflater.from(context)
        return when (viewType) {
            TYPE_HEADER -> {
                val vb = RijSoortRecentsHeaderBinding.inflate(inflater, parent, false)
                val holder = HeaderVH(vb)
                vb.cardAlleRecente.setOnClickListener {
                    val pos = holder.bindingAdapterPosition
                    if (pos != RecyclerView.NO_POSITION) {
                        val header = getItem(pos) as? RowUi.RecentsHeader ?: return@setOnClickListener
                        vb.cardAlleRecente.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        onToggleAllRecents(!header.allSelected)
                    }
                }
                holder
            }
            TYPE_FOOTER -> FooterVH(RijSoortRecentsFooterBinding.inflate(inflater, parent, false))
            TYPE_RECENTE -> {
                val vb = RijSoortRecenteBinding.inflate(inflater, parent, false)
                val holder = RecenteVH(vb)
                vb.cardSoort.setOnClickListener {
                    val pos = holder.bindingAdapterPosition
                    if (pos != RecyclerView.NO_POSITION) {
                        val row = getItem(pos) as? RowUi.RecenteSpecies ?: return@setOnClickListener
                        val nextChecked = !isSelected(row.item.soortId)
                        vb.cardSoort.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        onToggleSpecies(row.item.soortId, nextChecked, pos)
                    }
                }
                holder
            }
            else -> {
                val vb = RijSoortSelectieBinding.inflate(inflater, parent, false)
                val holder = SpeciesVH(vb)
                vb.cardSoort.setOnClickListener {
                    val pos = holder.bindingAdapterPosition
                    if (pos != RecyclerView.NO_POSITION) {
                        val row = getItem(pos) as? RowUi.Species ?: return@setOnClickListener
                        val nextChecked = !isSelected(row.item.soortId)
                        vb.cardSoort.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        onToggleSpecies(row.item.soortId, nextChecked, pos)
                    }
                }
                holder
            }
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        onBindViewHolder(holder, position, mutableListOf())
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int, payloads: MutableList<Any>) {
        when (holder) {
            is HeaderVH -> {
                val header = getItem(position) as RowUi.RecentsHeader
                val ctx = holder.itemView.context
                holder.vb.tvRecentsTitle.text = ctx.getString(
                    if (header.allSelected) R.string.soort_recents_all_selected else R.string.soort_recents_select_all,
                    header.recentsCount
                )
                holder.vb.tvRecentsSubtitle.setText(
                    if (header.allSelected) R.string.soort_recents_hint_deselect else R.string.soort_recents_hint_select
                )
                applyCardState(
                    card = holder.vb.cardAlleRecente,
                    checkView = holder.vb.tvRecentsCheck,
                    selected = header.allSelected,
                    isRecent = true
                )
            }
            is FooterVH -> {
                val footer = getItem(position) as RowUi.RecentsFooter
                holder.vb.tvAllSpeciesTitle.text = holder.itemView.context.getString(
                    R.string.soort_section_all,
                    footer.remainingCount
                )
            }
            is RecenteVH -> {
                val row = getItem(position) as RowUi.RecenteSpecies
                val id = row.item.soortId
                if (payloads.isEmpty() || !payloads.contains(PAYLOAD_SELECTION)) {
                    holder.vb.tvSoortNaam.text = row.item.naam
                    holder.vb.tvStatusBadge.visibility = if (isAlreadyActive(id)) View.VISIBLE else View.GONE
                }
                applyCardState(
                    card = holder.vb.cardSoort,
                    checkView = holder.vb.tvCheckIndicator,
                    selected = isSelected(id),
                    isRecent = true
                )
            }
            is SpeciesVH -> {
                val row = getItem(position) as RowUi.Species
                val id = row.item.soortId
                if (payloads.isEmpty() || !payloads.contains(PAYLOAD_SELECTION)) {
                    holder.vb.tvSoortNaam.text = row.item.naam
                    holder.vb.tvStatusBadge.visibility = if (isAlreadyActive(id)) View.VISIBLE else View.GONE
                }
                applyCardState(
                    card = holder.vb.cardSoort,
                    checkView = holder.vb.tvCheckIndicator,
                    selected = isSelected(id),
                    isRecent = false
                )
            }
        }
    }

    private fun applyCardState(
        card: MaterialCardView,
        checkView: android.widget.TextView,
        selected: Boolean,
        isRecent: Boolean
    ) {
        if (selected) {
            card.setCardBackgroundColor(selectedTileBg)
            card.strokeColor = selectedStroke
            checkView.setBackgroundResource(R.drawable.bg_vt5_check_checked)
            checkView.text = "✓"
        } else {
            card.setCardBackgroundColor(if (isRecent) recentTileBg else defaultTileBg)
            card.strokeColor = if (isRecent) recentStroke else defaultStroke
            checkView.setBackgroundResource(R.drawable.bg_vt5_check_unchecked)
            checkView.text = ""
        }
    }

    fun isHeader(position: Int): Boolean =
        position in 0 until itemCount && getItemViewType(position) == TYPE_HEADER

    fun isFooter(position: Int): Boolean =
        position in 0 until itemCount && getItemViewType(position) == TYPE_FOOTER

    fun notifySelectionChangedForIds(ids: Set<String>) {
        currentList.forEachIndexed { index, row ->
            val match = (row is RowUi.RecenteSpecies && row.item.soortId in ids) ||
                (row is RowUi.Species && row.item.soortId in ids)
            if (match) {
                notifyItemChanged(index, PAYLOAD_SELECTION)
            }
        }
    }
}
