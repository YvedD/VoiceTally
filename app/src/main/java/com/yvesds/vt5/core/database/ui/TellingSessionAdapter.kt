package com.yvesds.vt5.core.database.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.yvesds.vt5.R
import com.yvesds.vt5.core.database.entities.TellingHeader
import com.yvesds.vt5.databinding.ItemDbTellingSessieBinding
import com.yvesds.vt5.features.telling.TellingStatus

class TellingSessionAdapter(
    private val onClick: (TellingHeader) -> Unit,
    private val onReopen: (TellingHeader) -> Unit,
    private val onSelectionToggled: (String, Boolean) -> Unit,
) : ListAdapter<TellingListItemUi, TellingSessionAdapter.ViewHolder>(DIFF_CALLBACK) {

    companion object {
        private const val PAYLOAD_SELECTION = "payload_selection"

        private val DIFF_CALLBACK = object : DiffUtil.ItemCallback<TellingListItemUi>() {
            override fun areItemsTheSame(oldItem: TellingListItemUi, newItem: TellingListItemUi): Boolean {
                return oldItem.header.tellingid == newItem.header.tellingid
            }

            override fun areContentsTheSame(oldItem: TellingListItemUi, newItem: TellingListItemUi): Boolean {
                return oldItem == newItem
            }

            override fun getChangePayload(oldItem: TellingListItemUi, newItem: TellingListItemUi): Any? {
                return if (
                    oldItem.isSelected != newItem.isSelected &&
                    oldItem.copy(isSelected = newItem.isSelected) == newItem
                ) {
                    PAYLOAD_SELECTION
                } else {
                    null
                }
            }
        }
    }

    class ViewHolder(val binding: ItemDbTellingSessieBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemDbTellingSessieBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false,
        )
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val item = getItem(position)
        val context = holder.binding.root.context
        val header = item.header

        applySelectionState(holder.binding, item)

        holder.binding.tvTellingId.text = header.tellingid
        holder.binding.tvOnlineId.text = context.getString(
            R.string.db_telling_online_id,
            header.onlineid.ifBlank { context.getString(R.string.db_telling_online_id_na) },
        )
        holder.binding.tvTijd.text = context.getString(
            R.string.db_telling_tijd_range,
            item.formattedStart,
            item.formattedEnd,
        )
        holder.binding.tvStats.text = context.getString(
            R.string.db_telling_stats,
            item.recCount,
            item.speciesCount,
        )

        val (statusTextRes, statusBgRes, statusColorRes) = statusBadgeSpec(item.normalizedStatus)
        holder.binding.tvStatus.setText(statusTextRes)
        holder.binding.tvStatus.setBackgroundResource(statusBgRes)
        holder.binding.tvStatus.setTextColor(ContextCompat.getColor(context, statusColorRes))

        holder.binding.btnReopen.isVisible = !item.isImportLocked
        holder.binding.btnReopen.isEnabled = !item.isImportLocked && header.tellingid.isNotBlank()
        holder.binding.btnReopen.setOnClickListener {
            if (!item.isImportLocked) onReopen(header)
        }
        holder.binding.root.setOnClickListener { onClick(header) }
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int, payloads: MutableList<Any>) {
        if (PAYLOAD_SELECTION in payloads) {
            applySelectionState(holder.binding, getItem(position))
        } else {
            super.onBindViewHolder(holder, position, payloads)
        }
    }

    private fun applySelectionState(binding: ItemDbTellingSessieBinding, item: TellingListItemUi) {
        val context = binding.root.context
        binding.cbSelect.setOnCheckedChangeListener(null)
        binding.cbSelect.isChecked = item.isSelected
        binding.cbSelect.setOnCheckedChangeListener { _, isChecked ->
            onSelectionToggled(item.header.tellingid, isChecked)
        }

        val cardBgColor = if (item.isSelected) R.color.vt5_glass_tile_selected_bg else R.color.vt5_glass_tile_bg
        val strokeColor = if (item.isSelected) R.color.vt5_glass_cyan_bright else R.color.vt5_glass_cyan_stroke
        binding.root.setCardBackgroundColor(ContextCompat.getColor(context, cardBgColor))
        binding.root.strokeColor = ContextCompat.getColor(context, strokeColor)
    }

    private fun statusBadgeSpec(normalizedStatus: String): Triple<Int, Int, Int> {
        return when (normalizedStatus) {
            TellingStatus.GEUPLOAD -> Triple(
                R.string.db_telling_status_geupload,
                R.drawable.bg_badge_available,
                R.color.vt5_white,
            )
            TellingStatus.EDITED -> Triple(
                R.string.db_telling_status_edited,
                R.drawable.bg_badge_reconstructed,
                R.color.vt5_white,
            )
            TellingStatus.UPLOADING -> Triple(
                R.string.db_telling_status_uploading,
                R.drawable.bg_badge_todo,
                R.color.vt5_white,
            )
            TellingStatus.RETRY_NEEDED -> Triple(
                R.string.db_telling_status_retry,
                R.drawable.bg_badge_todo,
                R.color.vt5_white,
            )
            TellingStatus.GEARCHIVEERD -> Triple(
                R.string.db_telling_status_archief,
                R.drawable.bg_vt5_glass_badge,
                R.color.vt5_glass_subtitle_text,
            )
            else -> Triple(
                R.string.db_telling_status_actief,
                R.drawable.bg_badge_reconstructed,
                R.color.vt5_white,
            )
        }
    }
}
