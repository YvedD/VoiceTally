package com.yvesds.vt5.features.telling

import android.util.TypedValue
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.yvesds.vt5.R
import com.yvesds.vt5.databinding.ItemSpeechLogBinding
import com.yvesds.vt5.hoofd.InstellingenScherm
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * SpeechLogAdapter: light-weight RecyclerView adapter for speech logs.
 *
 * Changes:
 * - Default showPartialsInRow = false (TellingScherm composes the partial text; adapter stays cheap).
 * - No regex allocations in onBindViewHolder anymore.
 * - Rows are colorized by row.bron:
 *     - "final" -> bright green
 *     - "partial" -> subtle gray
 *     - "alias"  -> amber (example)
 *     - others  -> default text color
 * - Keeps minimal work in onBindViewHolder and relies on TellingScherm to provide already-processed row.tekst.
 * - Lettergrootte is nu configureerbaar via InstellingenScherm (gecached voor performance)
 */
class SpeechLogAdapter :
    ListAdapter<TellingScherm.SpeechLogRow, SpeechLogAdapter.VH>(Diff) {

    init {
        setHasStableIds(true)
    }
    
    private data class LogUpdatePayload(val row: TellingScherm.SpeechLogRow)

    // Gecachede lettergrootte en stijlkleuren voor betere performance
    private var stylePrefsLoaded: Boolean = false
    private var cachedPartialsTextSizeSp: Float = InstellingenScherm.DEFAULT_LETTERGROOTTE_SP.toFloat()
    private var cachedFinalsTextSizeSp: Float = InstellingenScherm.DEFAULT_LETTERGROOTTE_SP.toFloat()
    private var cachedPartialsTextColor: Int = android.graphics.Color.WHITE
    private var cachedUnmatchedPartialsTextColor: Int = InstellingenScherm.DEFAULT_UNMATCHED_PARTIALS_TEXT_COLOR
    private var cachedFinalsTextColor: Int = android.graphics.Color.WHITE
    private val pendingColor: Int = android.graphics.Color.rgb(255, 183, 77)
    private val errorColor: Int = android.graphics.Color.RED

    object Diff : DiffUtil.ItemCallback<TellingScherm.SpeechLogRow>() {
        override fun areItemsTheSame(
            oldItem: TellingScherm.SpeechLogRow,
            newItem: TellingScherm.SpeechLogRow
        ): Boolean {
            return when {
                !oldItem.rowKey.isNullOrBlank() && !newItem.rowKey.isNullOrBlank() -> oldItem.rowKey == newItem.rowKey
                else -> oldItem.ts == newItem.ts && oldItem.tekst == newItem.tekst && oldItem.bron == newItem.bron
            }
        }

        override fun areContentsTheSame(
            oldItem: TellingScherm.SpeechLogRow,
            newItem: TellingScherm.SpeechLogRow
        ): Boolean = oldItem == newItem

        override fun getChangePayload(
            oldItem: TellingScherm.SpeechLogRow,
            newItem: TellingScherm.SpeechLogRow
        ): Any? {
            return if (oldItem.ts == newItem.ts && oldItem.bron == newItem.bron) {
                LogUpdatePayload(newItem)
            } else {
                null
            }
        }
    }

    class VH(val vb: ItemSpeechLogBinding) : RecyclerView.ViewHolder(vb.root)

    private val timeFormatter: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.getDefault())
    private val zoneId: ZoneId = ZoneId.systemDefault()

    /**
     * If TellingScherm already composes the display text, set to false to avoid
     * additional work here. Default false for cheaper binds.
     */
    var showPartialsInRow: Boolean = false
    
    /**
     * Update de gecachede lettergrootte. Roep dit aan bij onResume van de Activity.
     */
    fun updateTextSize(textSizeSp: Int) {
        cachedPartialsTextSizeSp = textSizeSp.toFloat()
        cachedFinalsTextSizeSp = textSizeSp.toFloat()
    }

    fun updatePartialsTextSize(textSizeSp: Int) {
        cachedPartialsTextSizeSp = textSizeSp.toFloat()
    }

    fun updateFinalsTextSize(textSizeSp: Int) {
        cachedFinalsTextSizeSp = textSizeSp.toFloat()
    }

    /**
     * Update de gecachede tekstkleur voor partials logregels.
     */
    fun updatePartialsTextColor(argb: Int) {
        cachedPartialsTextColor = argb
    }

    /**
     * Update de gecachede tekstkleur voor niet-herkende partials logregels.
     */
    fun updateUnmatchedPartialsTextColor(argb: Int) {
        cachedUnmatchedPartialsTextColor = argb
    }

    /**
     * Update de gecachede tekstkleur voor finals logregels.
     */
    fun updateFinalsTextColor(argb: Int) {
        cachedFinalsTextColor = argb
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val context = parent.context
        if (!stylePrefsLoaded) {
            cachedPartialsTextSizeSp = InstellingenScherm.getPartialsTextSizeSp(context).toFloat()
            cachedFinalsTextSizeSp = InstellingenScherm.getFinalsTextSizeSp(context).toFloat()
            cachedPartialsTextColor = InstellingenScherm.getPartialsTextColor(context)
            cachedUnmatchedPartialsTextColor = InstellingenScherm.getUnmatchedPartialsTextColor(context)
            cachedFinalsTextColor = InstellingenScherm.getFinalsTextColor(context)
            stylePrefsLoaded = true
        }
        val vb = ItemSpeechLogBinding.inflate(LayoutInflater.from(context), parent, false)
        return VH(vb)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val row = getItem(position)
        holder.vb.tvTime.text = timeFormatter.format(Instant.ofEpochSecond(row.ts).atZone(zoneId))
        applyTextAndDeliveryState(holder, row, applyTextSize = true)
    }

    override fun onBindViewHolder(holder: VH, position: Int, payloads: MutableList<Any>) {
        if (payloads.isNotEmpty()) {
            val payload = payloads.last()
            if (payload is LogUpdatePayload) {
                applyTextAndDeliveryState(holder, payload.row, applyTextSize = false)
                return
            }
        }
        super.onBindViewHolder(holder, position, payloads)
    }

    private fun applyTextAndDeliveryState(
        holder: VH,
        row: TellingScherm.SpeechLogRow,
        applyTextSize: Boolean
    ) {
        holder.vb.tvMsg.text = row.tekst

        val defaultPartials = cachedPartialsTextColor
        val unmatchedPartials = cachedUnmatchedPartialsTextColor
        val defaultFinals = cachedFinalsTextColor
        val uploadedIconColor = holder.vb.tvDeliveryState.currentTextColor

        holder.vb.tvDeliveryState.text = ""
        holder.vb.tvDeliveryState.contentDescription = null
        holder.vb.tvDeliveryState.visibility = android.view.View.GONE

        when (row.bron) {
            "final" -> {
                if (applyTextSize) {
                    holder.vb.tvMsg.setTextSize(TypedValue.COMPLEX_UNIT_SP, cachedFinalsTextSizeSp)
                }
                val finalColor = when (row.deliveryState) {
                    TellingScherm.ObservationDeliveryState.PENDING -> pendingColor
                    TellingScherm.ObservationDeliveryState.REJECTED -> errorColor
                    else -> if (row.isPending) pendingColor else defaultFinals
                }
                holder.vb.tvMsg.setTextColor(finalColor)
                holder.vb.tvTime.setTextColor(finalColor)
                if (row.isUploadedToServer) {
                    holder.vb.tvDeliveryState.text = holder.itemView.context.getString(R.string.finals_log_uploaded_icon)
                    holder.vb.tvDeliveryState.contentDescription = holder.itemView.context.getString(R.string.finals_log_uploaded_content_description)
                    holder.vb.tvDeliveryState.setTextColor(uploadedIconColor)
                    holder.vb.tvDeliveryState.visibility = android.view.View.VISIBLE
                }
            }
            "partial" -> {
                if (applyTextSize) {
                    holder.vb.tvMsg.setTextSize(TypedValue.COMPLEX_UNIT_SP, cachedPartialsTextSizeSp)
                }
                val partialColor = if (row.isError) unmatchedPartials else defaultPartials
                holder.vb.tvMsg.setTextColor(partialColor)
                holder.vb.tvTime.setTextColor(partialColor)
            }
            "alias", "raw", "systeem", "manueel" -> {
                if (applyTextSize) {
                    holder.vb.tvMsg.setTextSize(TypedValue.COMPLEX_UNIT_SP, cachedPartialsTextSizeSp)
                }
                holder.vb.tvMsg.setTextColor(defaultPartials)
                holder.vb.tvTime.setTextColor(defaultPartials)
            }
            else -> {
                if (applyTextSize) {
                    holder.vb.tvMsg.setTextSize(TypedValue.COMPLEX_UNIT_SP, cachedPartialsTextSizeSp)
                }
                holder.vb.tvMsg.setTextColor(defaultPartials)
                holder.vb.tvTime.setTextColor(defaultPartials)
            }
        }
    }
    override fun getItemId(position: Int): Long {
        val item = getItem(position)
        val key = item.rowKey
        return if (!key.isNullOrBlank()) {
            key.hashCode().toLong()
        } else {
            31L * item.ts + item.tekst.hashCode() + item.bron.hashCode()
        }
    }
}