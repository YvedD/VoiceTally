package com.yvesds.vt5.features.telling

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.yvesds.vt5.databinding.ItemBirdnetDetectionBinding
import com.yvesds.vt5.features.birdnet.BirdNetDetection
import com.yvesds.vt5.features.birdnet.BirdNetSessionStore

/**
 * RecyclerView ListAdapter voor BirdNET-GO live-detecties.
 * Werkt op zowel smartphone (portrait) als SW600DP tablet schermen.
 *
 * - Gebruikt DiffUtil + stabiele IDs + AddedStatePayload (geen notifyDataSetChanged()).
 * - Nederlandse soortnaam wordt vooraf op Dispatchers.Default opgelost in BirdNetSseClient.
 * - Gecachede kleur-ints (geen Color.parseColor() in onBindViewHolder).
 * - Click-listeners staan in onCreateViewHolder met holder.bindingAdapterPosition.
 */
class BirdNetDetectionAdapter :
    ListAdapter<BirdNetDetectionAdapter.DetectionUiItem, BirdNetDetectionAdapter.VH>(Diff) {

    companion object {
        /** Maximaal aantal detecties dat in de lijst gehouden wordt. */
        const val MAX_ITEMS = 30

        private const val COLOR_CONFIDENCE_HIGH = 0xFF00E676.toInt()
        private const val COLOR_CONFIDENCE_MID = 0xFFFFEB3B.toInt()
        private const val COLOR_CONFIDENCE_LOW = 0xFFFF7043.toInt()
    }

    data class DetectionUiItem(
        val detection: BirdNetDetection,
        val dutchName: String,
        val isAddedToCount: Boolean
    )

    private data class AddedStatePayload(val isAddedToCount: Boolean)

    private object Diff : DiffUtil.ItemCallback<DetectionUiItem>() {
        override fun areItemsTheSame(oldItem: DetectionUiItem, newItem: DetectionUiItem): Boolean {
            return oldItem.detection.deduplicationKey == newItem.detection.deduplicationKey
        }

        override fun areContentsTheSame(oldItem: DetectionUiItem, newItem: DetectionUiItem): Boolean {
            return oldItem == newItem
        }

        override fun getChangePayload(oldItem: DetectionUiItem, newItem: DetectionUiItem): Any? {
            return if (oldItem.detection == newItem.detection &&
                oldItem.dutchName == newItem.dutchName &&
                oldItem.isAddedToCount != newItem.isAddedToCount
            ) {
                AddedStatePayload(newItem.isAddedToCount)
            } else {
                null
            }
        }
    }

    init {
        setHasStableIds(true)
    }

    // ─── Callbacks ────────────────────────────────────────────────────────────

    /** Callback wanneer de gebruiker de checkbox van een detectie aantikt om op te nemen in de telling. */
    var onDetectionAddedToCount: ((BirdNetDetection) -> Unit)? = null

    // ─── State ────────────────────────────────────────────────────────────────

    private val items = mutableListOf<DetectionUiItem>()
    private val knownKeys = mutableSetOf<String>()
    private val addedKeys = mutableSetOf<String>()

    // ─── ViewHolder ───────────────────────────────────────────────────────────

    class VH(val binding: ItemBirdnetDetectionBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemBirdnetDetectionBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        val holder = VH(binding)
        binding.cbAddToCount.setOnCheckedChangeListener(null)

        val onToggleClick = {
            val pos = holder.bindingAdapterPosition
            if (pos != RecyclerView.NO_POSITION) {
                handleItemToggled(pos)
            }
        }

        binding.cbAddToCount.setOnClickListener { onToggleClick() }
        binding.root.setOnClickListener { onToggleClick() }
        return holder
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = getItem(position)
        val det = item.detection

        with(holder.binding) {
            tvBirdTime.text = det.time.take(8)
            tvBirdCommonName.text = item.dutchName
            tvBirdScientificName.text = det.scientificName.ifBlank { det.commonName }

            val pct = det.displayConfidencePct
            tvBirdConfidence.text = "$pct%"
            tvBirdConfidence.setTextColor(
                when {
                    pct >= 80 -> COLOR_CONFIDENCE_HIGH
                    pct >= 60 -> COLOR_CONFIDENCE_MID
                    else -> COLOR_CONFIDENCE_LOW
                }
            )

            applyAddedState(holder, item.isAddedToCount)
        }
    }

    override fun onBindViewHolder(holder: VH, position: Int, payloads: MutableList<Any>) {
        if (payloads.isNotEmpty()) {
            val payload = payloads.last()
            if (payload is AddedStatePayload) {
                applyAddedState(holder, payload.isAddedToCount)
                return
            }
        }
        super.onBindViewHolder(holder, position, payloads)
    }

    private fun applyAddedState(holder: VH, isAdded: Boolean) {
        holder.binding.cbAddToCount.isChecked = isAdded
        holder.binding.cbAddToCount.isEnabled = !isAdded
    }

    private fun handleItemToggled(position: Int) {
        val item = currentList.getOrNull(position) ?: return
        val key = item.detection.deduplicationKey
        if (addedKeys.contains(key) || BirdNetSessionStore.isAddedToCount(key)) return

        addedKeys.add(key)
        BirdNetSessionStore.markAddedToCount(key)

        val idx = items.indexOfFirst { it.detection.deduplicationKey == key }
        if (idx >= 0) {
            items[idx] = items[idx].copy(isAddedToCount = true)
            submitList(items.toList())
        }
        onDetectionAddedToCount?.invoke(item.detection)
    }

    override fun getItemId(position: Int): Long {
        return getItem(position).detection.deduplicationKey.hashCode().toLong()
    }

    // ─── Publieke mutatie-API ─────────────────────────────────────────────────

    /**
     * Herstelt alle detecties vanuit de persistente [BirdNetSessionStore]
     * (bijvoorbeeld wanneer de gebruiker terugkeert naar TellingScherm).
     */
    fun restoreFromSession(onCommitted: (() -> Unit)? = null) {
        items.clear()
        knownKeys.clear()
        addedKeys.clear()

        val savedDetections = BirdNetSessionStore.getDetections()
        val savedAdded = BirdNetSessionStore.getAddedKeys()
        addedKeys.addAll(savedAdded)

        for (det in savedDetections) {
            val key = det.deduplicationKey
            if (!knownKeys.add(key)) continue
            items.add(
                DetectionUiItem(
                    detection = det,
                    dutchName = displayNameFor(det),
                    isAddedToCount = addedKeys.contains(key)
                )
            )
        }

        submitList(items.toList(), onCommitted)
    }

    /**
     * Voeg een nieuwe detectie onderaan de lijst toe (nieuwste onderaan).
     */
    fun addDetection(detection: BirdNetDetection, onCommitted: (() -> Unit)? = null) {
        val key = detection.deduplicationKey
        if (!knownKeys.add(key)) return

        BirdNetSessionStore.addDetection(detection)

        val isAdded = addedKeys.contains(key) || BirdNetSessionStore.isAddedToCount(key)
        if (isAdded) {
            addedKeys.add(key)
        }

        items.add(
            DetectionUiItem(
                detection = detection,
                dutchName = displayNameFor(detection),
                isAddedToCount = isAdded
            )
        )

        while (items.size > MAX_ITEMS) {
            val removed = items.removeAt(0)
            val removedKey = removed.detection.deduplicationKey
            knownKeys.remove(removedKey)
            addedKeys.remove(removedKey)
        }

        submitList(items.toList(), onCommitted)
    }

    /**
     * Wis de volledige lijst.
     */
    fun clear() {
        BirdNetSessionStore.clear()
        items.clear()
        knownKeys.clear()
        addedKeys.clear()
        submitList(emptyList())
    }

    private fun displayNameFor(detection: BirdNetDetection): String {
        return detection.resolvedDutchName.ifBlank {
            detection.commonName.ifBlank { detection.scientificName }
        }
    }
}
