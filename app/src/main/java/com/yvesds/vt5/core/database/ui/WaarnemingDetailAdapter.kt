package com.yvesds.vt5.core.database.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.yvesds.vt5.R
import com.yvesds.vt5.core.database.entities.Waarneming
import com.yvesds.vt5.databinding.ItemDbWaarnemingBinding

data class WaarnemingDetailItemUi(
    val record: Waarneming,
    val indexOneBased: Int,
    val speciesName: String,
    val detailsLine: String,
    val mainCountText: String,
    val returnCount: Int,
    val canDelete: Boolean,
)

class WaarnemingDetailAdapter(
    private val onRecordClick: (Waarneming) -> Unit,
    private val onDeleteClick: (Waarneming) -> Unit,
) : ListAdapter<WaarnemingDetailItemUi, WaarnemingDetailAdapter.ViewHolder>(DIFF_CALLBACK) {

    companion object {
        private val DIFF_CALLBACK = object : DiffUtil.ItemCallback<WaarnemingDetailItemUi>() {
            override fun areItemsTheSame(
                oldItem: WaarnemingDetailItemUi,
                newItem: WaarnemingDetailItemUi,
            ): Boolean {
                return (oldItem.record.tellingid == newItem.record.tellingid) &&
                    (oldItem.record.idLocal == newItem.record.idLocal)
            }

            override fun areContentsTheSame(
                oldItem: WaarnemingDetailItemUi,
                newItem: WaarnemingDetailItemUi,
            ): Boolean {
                return oldItem == newItem
            }
        }
    }

    class ViewHolder(val binding: ItemDbWaarnemingBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = ItemDbWaarnemingBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false,
        )
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val item = getItem(position)
        val b = holder.binding

        b.tvIndex.text = item.indexOneBased.toString()
        b.tvSoortNaam.text = item.speciesName
        b.tvDetails.text = item.detailsLine
        b.tvAantal.text = item.mainCountText

        b.tvAantalTerug.isVisible = item.returnCount > 0
        if (item.returnCount > 0) {
            b.tvAantalTerug.text = b.root.context.getString(R.string.db_detail_return_count, item.returnCount)
        }

        b.btnDeleteRecord.isVisible = item.canDelete
        b.btnDeleteRecord.setOnClickListener { onDeleteClick(item.record) }
        b.root.setOnClickListener { onRecordClick(item.record) }
    }
}
