package com.yvesds.vt5.features.telling

import android.app.Activity
import android.view.GestureDetector
import android.view.MotionEvent
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.recyclerview.widget.SimpleItemAnimator
import com.google.android.flexbox.AlignItems
import com.google.android.flexbox.FlexDirection
import com.google.android.flexbox.FlexWrap
import com.google.android.flexbox.FlexboxLayoutManager
import com.google.android.flexbox.JustifyContent
import com.yvesds.vt5.R
import com.yvesds.vt5.databinding.SchermTellingBinding

/**
 * TellingUiManager: Manages UI setup for TellingScherm.
 * 
 * Responsibilities:
 * - Setting up RecyclerViews (partials, finals, tiles)
 * - Configuring adapters and layout managers
 * - Setting up gesture detectors for tap handling
 * - Button click handling setup
 */
class TellingUiManager(
    private val activity: Activity,
    private val binding: SchermTellingBinding
) {
    private lateinit var partialsAdapter: SpeechLogAdapter
    private lateinit var finalsAdapter: SpeechLogAdapter
    private lateinit var tilesAdapter: SpeciesTileAdapter
    private lateinit var birdNetAdapter: BirdNetDetectionAdapter
    private var lastPartialsCount: Int = 0
    private var lastPartialsTailId: String? = null
    private var lastFinalsCount: Int = 0
    private var lastFinalsTailId: String? = null

    // Callbacks
    var onPartialTapCallback: ((Int, TellingScherm.SpeechLogRow) -> Unit)? = null
    var onFinalTapCallback: ((Int, TellingScherm.SpeechLogRow) -> Unit)? = null
    var onTileSingleTapCallback: ((Int) -> Unit)? = null
    var onTileDoubleTapCallback: ((Int) -> Unit)? = null
    var onTileLongPressCallback: ((Int) -> Unit)? = null
    var onAddSoortenCallback: (() -> Unit)? = null
    var onOpenAliasStudioCallback: (() -> Unit)? = null
    var onAfrondenCallback: (() -> Unit)? = null
    var onSaveCloseCallback: ((List<TellingScherm.SoortRow>) -> Unit)? = null
    var onOpenSettingsCallback: (() -> Unit)? = null
    var onToggleAlarmCallback: (() -> Unit)? = null
    var onMasterClientConnectionCallback: (() -> Unit)? = null
    var onShowMasterQrCallback: (() -> Unit)? = null
    var onBirdNetCallback: (() -> Unit)? = null
    var onInfoTellingCallback: (() -> Unit)? = null

    /**
     * Setup partials RecyclerView with tap handling.
     */
    fun setupPartialsRecyclerView() {
        val layoutManager = LinearLayoutManager(activity)
        layoutManager.stackFromEnd = true
        binding.recyclerViewSpeechPartials.layoutManager = layoutManager
        binding.recyclerViewSpeechPartials.setHasFixedSize(true)
        (binding.recyclerViewSpeechPartials.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        
        partialsAdapter = SpeechLogAdapter()
        partialsAdapter.showPartialsInRow = true
        binding.recyclerViewSpeechPartials.adapter = partialsAdapter

        // Gesture handling for partials
        val gestureDetector = GestureDetector(activity, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                val child = binding.recyclerViewSpeechPartials.findChildViewUnder(e.x, e.y)
                if (child != null) {
                    val pos = binding.recyclerViewSpeechPartials.getChildAdapterPosition(child)
                    if (pos != RecyclerView.NO_POSITION) {
                        val row = partialsAdapter.currentList.getOrNull(pos) ?: return true
                        onPartialTapCallback?.invoke(pos, row)
                    }
                }
                return true
            }
        })

        binding.recyclerViewSpeechPartials.addOnItemTouchListener(object : RecyclerView.OnItemTouchListener {
            override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
                return gestureDetector.onTouchEvent(e)
            }
            override fun onTouchEvent(rv: RecyclerView, e: MotionEvent) {}
            override fun onRequestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {}
        })
    }

    /**
     * Setup finals RecyclerView with tap handling.
     */
    fun setupFinalsRecyclerView() {
        val layoutManager = LinearLayoutManager(activity)
        layoutManager.stackFromEnd = true
        binding.recyclerViewSpeechFinals.layoutManager = layoutManager
        binding.recyclerViewSpeechFinals.setHasFixedSize(true)
        (binding.recyclerViewSpeechFinals.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        
        finalsAdapter = SpeechLogAdapter()
        finalsAdapter.showPartialsInRow = false
        binding.recyclerViewSpeechFinals.adapter = finalsAdapter

        // Gesture handling for finals
        val gestureDetector = GestureDetector(activity, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                val child = binding.recyclerViewSpeechFinals.findChildViewUnder(e.x, e.y)
                if (child != null) {
                    val pos = binding.recyclerViewSpeechFinals.getChildAdapterPosition(child)
                    if (pos != RecyclerView.NO_POSITION) {
                        val row = finalsAdapter.currentList.getOrNull(pos) ?: return true
                        onFinalTapCallback?.invoke(pos, row)
                    }
                }
                return true
            }
        })

        binding.recyclerViewSpeechFinals.addOnItemTouchListener(object : RecyclerView.OnItemTouchListener {
            override fun onInterceptTouchEvent(rv: RecyclerView, e: MotionEvent): Boolean {
                return gestureDetector.onTouchEvent(e)
            }
            override fun onTouchEvent(rv: RecyclerView, e: MotionEvent) {}
            override fun onRequestDisallowInterceptTouchEvent(disallowIntercept: Boolean) {}
        })
    }

    /**
     * Setup species tiles RecyclerView with Flexbox layout.
     */
    fun setupSpeciesTilesRecyclerView() {
        val flexboxLayoutManager = FlexboxLayoutManager(activity).apply {
            flexDirection = FlexDirection.ROW
            flexWrap = FlexWrap.WRAP
            justifyContent = JustifyContent.FLEX_START
            alignItems = AlignItems.STRETCH
        }
        binding.recyclerViewSpecies.layoutManager = flexboxLayoutManager
        (binding.recyclerViewSpecies.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false

        tilesAdapter = SpeciesTileAdapter(
            { position: Int -> onTileSingleTapCallback?.invoke(position) },
            { position: Int -> onTileDoubleTapCallback?.invoke(position) },
            { position: Int -> onTileLongPressCallback?.invoke(position) }
        )
        binding.recyclerViewSpecies.adapter = tilesAdapter
    }

    /**
     * Setup BirdNet detections RecyclerView (stackFromEnd = true, nieuwste onderaan).
     */
    fun setupBirdNetRecyclerView() {
        val layoutManager = LinearLayoutManager(activity)
        layoutManager.stackFromEnd = true
        binding.recyclerViewBirdNetDetections.layoutManager = layoutManager
        binding.recyclerViewBirdNetDetections.setHasFixedSize(true)
        (binding.recyclerViewBirdNetDetections.itemAnimator as? SimpleItemAnimator)?.supportsChangeAnimations = false
        
        birdNetAdapter = BirdNetDetectionAdapter()
        binding.recyclerViewBirdNetDetections.adapter = birdNetAdapter
    }

    /**
     * Scrollt de BirdNET-GO detectielijst automatisch naar het meest recente item onderaan.
     */
    fun scrollBirdNetToBottom() {
        val count = birdNetAdapter.itemCount
        if (count > 0) {
            binding.recyclerViewBirdNetDetections.post {
                binding.recyclerViewBirdNetDetections.smoothScrollToPosition(count - 1)
            }
        }
    }

    /**
     * Expose adapters so the Activity can reuse the exact instances
     * attached to the RecyclerViews.
     */
    fun getTilesAdapter(): SpeciesTileAdapter = tilesAdapter
    fun getPartialsAdapter(): SpeechLogAdapter = partialsAdapter
    fun getFinalsAdapter(): SpeechLogAdapter = finalsAdapter
    fun getBirdNetAdapter(): BirdNetDetectionAdapter = birdNetAdapter

    /**
     * Toggles visibility of the BirdNet detections card and label.
     */
    fun setBirdNetDetectionsVisible(visible: Boolean) {
        val visibility = if (visible) android.view.View.VISIBLE else android.view.View.GONE
        binding.cardBirdNetDetections.visibility = visibility
        binding.labelBirdNet.visibility = visibility
    }

    /**
     * Setup button click handlers.
     */
    fun setupButtons() {
        binding.btnAddSoorten.setOnClickListener {
            onAddSoortenCallback?.invoke()
        }

        binding.btnAliasStudio.setOnClickListener {
            onOpenAliasStudioCallback?.invoke()
        }

        binding.btnAfronden.setOnClickListener {
            onAfrondenCallback?.invoke()
        }

        binding.btnSaveClose.setOnClickListener {
            val current = tilesAdapter.currentList
            onSaveCloseCallback?.invoke(current)
        }

        binding.btnOpenSettings.setOnClickListener {
            onOpenSettingsCallback?.invoke()
        }

        binding.btnToggleAlarm.setOnClickListener {
            onToggleAlarmCallback?.invoke()
        }

        binding.btnMasterClientConnection.setOnClickListener {
            onMasterClientConnectionCallback?.invoke()
        }

        binding.btnShowMasterQr.setOnClickListener {
            onShowMasterQrCallback?.invoke()
        }

        binding.btnBirdNet.setOnClickListener {
            onBirdNetCallback?.invoke()
        }

        binding.btnInfoTelling.setOnClickListener {
            onInfoTellingCallback?.invoke()
        }
    }

    private fun tailIdOf(list: List<TellingScherm.SpeechLogRow>): String? {
        val row = list.lastOrNull() ?: return null
        return row.rowKey?.takeIf { it.isNotBlank() } ?: "${row.ts}|${row.bron}"
    }

    /**
     * Update partials adapter with new list.
     */
    fun updatePartials(list: List<TellingScherm.SpeechLogRow>) {
        val prevCount = lastPartialsCount
        val prevTailId = lastPartialsTailId
        val newTailId = tailIdOf(list)
        val shouldScroll = list.isNotEmpty() && (list.size > prevCount || newTailId != prevTailId)
        lastPartialsCount = list.size
        lastPartialsTailId = newTailId

        partialsAdapter.submitList(list) {
            if (shouldScroll) {
                binding.recyclerViewSpeechPartials.post {
                    if (partialsAdapter.itemCount > 0) {
                        binding.recyclerViewSpeechPartials.smoothScrollToPosition(partialsAdapter.itemCount - 1)
                    }
                }
            }
        }
    }

    /**
     * Update finals adapter with new list.
     */
    fun updateFinals(list: List<TellingScherm.SpeechLogRow>) {
        val prevCount = lastFinalsCount
        val prevTailId = lastFinalsTailId
        val newTailId = tailIdOf(list)
        val shouldScroll = list.isNotEmpty() && (list.size > prevCount || newTailId != prevTailId)
        lastFinalsCount = list.size
        lastFinalsTailId = newTailId

        finalsAdapter.submitList(list) {
            if (shouldScroll) {
                binding.recyclerViewSpeechFinals.post {
                    if (finalsAdapter.itemCount > 0) {
                        binding.recyclerViewSpeechFinals.smoothScrollToPosition(finalsAdapter.itemCount - 1)
                    }
                }
            }
        }
    }

    /**
     * Update tiles adapter with new list.
     */
    fun updateTiles(list: List<TellingScherm.SoortRow>) {
        tilesAdapter.submitList(list)
    }

    /**
     * Get current tiles list.
     */
    fun getCurrentTiles(): List<TellingScherm.SoortRow> {
        return tilesAdapter.currentList
    }

    /**
     * Get current partials list.
     */
    fun getCurrentPartials(): List<TellingScherm.SpeechLogRow> {
        return partialsAdapter.currentList
    }

    /**
     * Get current finals list.
     */
    fun getCurrentFinals(): List<TellingScherm.SpeechLogRow> {
        return finalsAdapter.currentList
    }
}
