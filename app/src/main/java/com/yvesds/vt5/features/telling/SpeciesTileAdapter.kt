package com.yvesds.vt5.features.telling

import android.annotation.SuppressLint
import android.graphics.Color
import android.util.TypedValue
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.yvesds.vt5.R
import com.yvesds.vt5.databinding.ItemSpeciesTileBinding
import com.yvesds.vt5.hoofd.InstellingenScherm

/**
 * Adapter voor soort-tegels met optimalisaties voor efficiente updates:
 * - Efficiënt DiffUtil met payloads voor alleen aantal-wijzigingen
 * - ViewHolder pattern met bindingadapter pattern
 * - Stabiele IDs voor betere animaties
 * - Herstelde ripple-feedback en haptiek zonder dubbele performClick()
 * - Optionele uitschakeling van double-tap voor 0ms single-tap latency tijdens piektrek
 */
class SpeciesTileAdapter(
    private val onTileSingleTap: (position: Int) -> Unit,
    private val onTileDoubleTap: (position: Int) -> Unit,
    private val onTileLongPress: (position: Int) -> Unit
) : ListAdapter<TellingScherm.SoortRow, SpeciesTileAdapter.VH>(Diff) {

    private data class CountPayload(
        val countMain: Int,
        val countReturn: Int,
        val pendingMainCount: Int
    )

    init {
        setHasStableIds(true)
    }

    // Gecachede lettergrootte, double-tap modus en themakleuren voor betere performance
    private var textSizeLoaded: Boolean = false
    private var cachedTextSizeSp: Float = InstellingenScherm.DEFAULT_LETTERGROOTTE_SP.toFloat()
    private var doubleTapEnabled: Boolean = true
    private var colorsLoaded: Boolean = false
    private var pendingColor: Int = 0
    private val defaultNameColor: Int = Color.WHITE
    private var defaultMainColor: Int = 0
    private var defaultReturnColor: Int = 0
    private var defaultStrokeColor: Int = 0
    private var defaultCardBgColor: Int = 0
    private var pendingCardBgColor: Int = 0

    object Diff : DiffUtil.ItemCallback<TellingScherm.SoortRow>() {
        override fun areItemsTheSame(
            oldItem: TellingScherm.SoortRow,
            newItem: TellingScherm.SoortRow
        ): Boolean = oldItem.soortId == newItem.soortId

        override fun areContentsTheSame(
            oldItem: TellingScherm.SoortRow,
            newItem: TellingScherm.SoortRow
        ): Boolean = oldItem.soortId == newItem.soortId &&
            oldItem.naam == newItem.naam &&
            oldItem.countMain == newItem.countMain &&
            oldItem.countReturn == newItem.countReturn &&
            oldItem.pendingMainCount == newItem.pendingMainCount

        override fun getChangePayload(
            oldItem: TellingScherm.SoortRow,
            newItem: TellingScherm.SoortRow
        ): Any? {
            if (oldItem.soortId == newItem.soortId &&
                oldItem.naam == newItem.naam &&
                (
                    oldItem.countMain != newItem.countMain ||
                        oldItem.countReturn != newItem.countReturn ||
                        oldItem.pendingMainCount != newItem.pendingMainCount
                    )
            ) {
                return CountPayload(newItem.countMain, newItem.countReturn, newItem.pendingMainCount)
            }
            return null
        }
    }

    class VH(val vb: ItemSpeciesTileBinding) : RecyclerView.ViewHolder(vb.root)

    /**
     * Update de gecachede lettergrootte. Roep dit aan bij onResume van de Activity.
     */
    fun updateTextSize(textSizeSp: Int) {
        val newSize = textSizeSp.toFloat()
        val changed = textSizeLoaded && cachedTextSizeSp != newSize
        cachedTextSizeSp = newSize
        textSizeLoaded = true
        if (changed && itemCount > 0) {
            notifyItemRangeChanged(0, itemCount)
        }
    }

    /**
     * Schakelt dubbeltik in/uit. Wanneer uitgeschakeld vuurt single-tap direct op onSingleTapUp (0ms vertraging).
     */
    fun updateDoubleTapEnabled(enabled: Boolean) {
        doubleTapEnabled = enabled
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val context = parent.context
        if (!textSizeLoaded) {
            cachedTextSizeSp = InstellingenScherm.getLettergroottTegelsSp(context).toFloat()
            textSizeLoaded = true
        }
        if (!colorsLoaded) {
            pendingColor = context.getColor(R.color.vt5_orange)
            defaultMainColor = context.getColor(R.color.vt5_green)
            defaultReturnColor = context.getColor(R.color.vt5_glass_cyan_bright)
            defaultStrokeColor = context.getColor(R.color.vt5_glass_cyan_stroke)
            defaultCardBgColor = context.getColor(R.color.vt5_glass_tile_bg)
            pendingCardBgColor = context.getColor(R.color.vt5_glass_tile_pending_bg)
            colorsLoaded = true
        }

        val vb = ItemSpeciesTileBinding.inflate(LayoutInflater.from(context), parent, false)
        val holder = VH(vb)
        // Houd een kliklistener actief zodat ripple-feedback en toegankelijkheid behouden blijven.
        vb.tileRoot.setOnClickListener { }

        val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                if (doubleTapEnabled) return false
                val pos = holder.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    vb.tileRoot.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    onTileSingleTap(pos)
                }
                return true
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (!doubleTapEnabled) return false
                val pos = holder.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    vb.tileRoot.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    onTileSingleTap(pos)
                }
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (!doubleTapEnabled) return false
                val pos = holder.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    vb.tileRoot.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                    onTileDoubleTap(pos)
                }
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                val pos = holder.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    vb.tileRoot.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                    onTileLongPress(pos)
                }
            }
        })

        // Retourneer false zodat MaterialCardView het touch-event blijft verwerken voor de ripple-animatie.
        vb.tileRoot.setOnTouchListener { _, event ->
            gestureDetector.onTouchEvent(event)
            false
        }
        return holder
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        bindRow(holder, getItem(position))
    }

    private fun bindRow(holder: VH, row: TellingScherm.SoortRow) {
        holder.vb.tvName.text = row.naam
        holder.vb.tvCountMain.text = row.countMain.toString()
        holder.vb.tvCountReturn.text = row.countReturn.toString()

        holder.vb.tvName.setTextSize(TypedValue.COMPLEX_UNIT_SP, cachedTextSizeSp)
        holder.vb.tvCountMain.setTextSize(TypedValue.COMPLEX_UNIT_SP, cachedTextSizeSp)
        holder.vb.tvCountSeparator.setTextSize(
            TypedValue.COMPLEX_UNIT_SP,
            (cachedTextSizeSp * 0.85f).coerceAtLeast(10f)
        )
        holder.vb.tvCountReturn.setTextSize(TypedValue.COMPLEX_UNIT_SP, cachedTextSizeSp)

        applyPendingState(holder, row.pendingMainCount > 0)
    }

    private fun applyPendingState(holder: VH, hasPending: Boolean) {
        val strokeColor = if (hasPending) pendingColor else defaultStrokeColor
        val cardBgColor = if (hasPending) pendingCardBgColor else defaultCardBgColor

        holder.vb.tvName.setTextColor(if (hasPending) pendingColor else defaultNameColor)
        holder.vb.tvCountMain.setTextColor(if (hasPending) pendingColor else defaultMainColor)
        holder.vb.tvCountReturn.setTextColor(defaultReturnColor)
        holder.vb.tileRoot.setCardBackgroundColor(cardBgColor)
        holder.vb.tileRoot.strokeColor = strokeColor
    }

    override fun onBindViewHolder(holder: VH, position: Int, payloads: MutableList<Any>) {
        if (payloads.isNotEmpty()) {
            val payload = payloads.last()
            if (payload is CountPayload) {
                holder.vb.tvCountMain.text = payload.countMain.toString()
                holder.vb.tvCountReturn.text = payload.countReturn.toString()
                applyPendingState(holder, payload.pendingMainCount > 0)
                return
            }
        }

        super.onBindViewHolder(holder, position, payloads)
    }

    override fun getItemId(position: Int): Long {
        return getItem(position).soortId.hashCode().toLong()
    }
}
