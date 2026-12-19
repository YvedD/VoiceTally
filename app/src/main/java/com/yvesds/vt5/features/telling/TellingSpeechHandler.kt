package com.yvesds.vt5.features.telling

import android.app.Activity
import android.content.SharedPreferences
import android.util.Log
import android.view.KeyEvent
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.yvesds.vt5.core.opslag.SaFStorageHelper
import com.yvesds.vt5.features.speech.AliasSpeechParser
import com.yvesds.vt5.features.speech.MatchContext
import com.yvesds.vt5.features.speech.MatchResult
import com.yvesds.vt5.features.speech.SpeechRecognitionManager
import com.yvesds.vt5.features.speech.VolumeKeyHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * TellingSpeechHandler: Manages speech recognition for TellingScherm.
 * 
 * Responsibilities:
 * - Initialize and manage SpeechRecognitionManager
 * - Handle volume key input for speech activation
 * - Process speech hypotheses and match results
 * - Manage speech-to-species matching context
 */
class TellingSpeechHandler(
    private val activity: Activity,
    private val lifecycleOwner: LifecycleOwner,
    private val safHelper: SaFStorageHelper,
    private val prefs: SharedPreferences
) {
    companion object {
        private const val TAG = "TellingSpeechHandler"
        private const val PREF_ASR_SILENCE_MS = "pref_asr_silence_ms"
        private const val DEFAULT_SILENCE_MS = 1500
    }

    // Speech components
    private lateinit var speechRecognitionManager: SpeechRecognitionManager
    private lateinit var volumeKeyHandler: VolumeKeyHandler
    private lateinit var aliasParser: AliasSpeechParser
    private var speechInitialized = false

    // Cached match context
    @Volatile
    private var cachedMatchContext: MatchContext? = null

    // Callbacks
    var onHypothesesReceived: ((String, List<Pair<String, Float>>, List<String>) -> Unit)? = null
    var onPendingMatchResult: ((String, MatchResult) -> Unit)? = null
    var onRawResult: ((String) -> Unit)? = null
    var onListeningStarted: (() -> Unit)? = null

    private val utteranceSequence = AtomicLong(0)

    /**
     * Initialize speech recognition system.
     */
    fun initialize() {
        try {
            speechRecognitionManager = SpeechRecognitionManager(activity)
            speechRecognitionManager.initialize()

            val savedMs = prefs.getInt(PREF_ASR_SILENCE_MS, DEFAULT_SILENCE_MS)
            val effectiveSilenceMs = maxOf(savedMs, DEFAULT_SILENCE_MS)
            speechRecognitionManager.setSilenceStopMillis(effectiveSilenceMs.toLong())
            Log.i(TAG, "ASR silence window set to ${effectiveSilenceMs}ms (saved=$savedMs)")

            // Ensure alias parser is ready
            if (!::aliasParser.isInitialized) {
                aliasParser = AliasSpeechParser(activity.applicationContext, safHelper)
            }
            aliasParser.setPendingResultListener { utteranceId, result ->
                onPendingMatchResult?.invoke(utteranceId, result)
            }

            // Load alias internals for ASR engine
            lifecycleOwner.lifecycleScope.launch(Dispatchers.IO) {
                try {
                    speechRecognitionManager.loadAliases()
                } catch (ex: Exception) {
                    Log.w(TAG, "speechRecognitionManager.loadAliases failed: ${ex.message}", ex)
                }
            }

            // Set up listeners
            speechRecognitionManager.setOnHypothesesListener { hypotheses, partials ->
                val utteranceId = buildUtteranceId()
                onHypothesesReceived?.invoke(utteranceId, hypotheses, partials)
            }

            speechRecognitionManager.setOnRawResultListener { rawText ->
                onRawResult?.invoke(rawText)
            }

            speechInitialized = true
        } catch (e: Exception) {
            Log.e(TAG, "Error initializing speech recognition", e)
            throw e
        }
    }

    /**
     * Initialize volume key handler for speech activation.
     */
    fun initializeVolumeKeyHandler() {
        try {
            volumeKeyHandler = VolumeKeyHandler(activity)
            volumeKeyHandler.setOnVolumeUpListener {
                startListening()
            }
            volumeKeyHandler.register()
        } catch (e: Exception) {
            Log.e(TAG, "Error initializing volume key handler", e)
        }
    }

    /**
     * Start listening for speech input.
     */
    fun startListening() {
        if (speechInitialized && !speechRecognitionManager.isCurrentlyListening()) {
            speechRecognitionManager.startListening()
            onListeningStarted?.invoke()
        }
    }

    /**
     * Handle key down events for volume key detection.
     */
    fun handleKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (::volumeKeyHandler.isInitialized && volumeKeyHandler.isVolumeUpEvent(keyCode)) {
            startListening()
            return true
        }
        return false
    }

    /**
     * Load aliases for speech recognition.
     */
    suspend fun loadAliases(forceReload: Boolean = false) {
        if (::speechRecognitionManager.isInitialized) {
            withContext(Dispatchers.IO) {
                try {
                    speechRecognitionManager.loadAliases(forceReload = forceReload)
                } catch (ex: Exception) {
                    Log.w(TAG, "speechRecognitionManager.loadAliases failed: ${ex.message}", ex)
                }
            }
        }
    }

    /**
     * Parse speech hypotheses using the alias parser.
     */
    suspend fun parseSpokenWithHypotheses(
        utteranceId: String,
        hypotheses: List<Pair<String, Float>>,
        matchContext: MatchContext,
        partials: List<String>,
        asrWeight: Double = 0.4
    ): MatchResult {
        return withContext(Dispatchers.Default) {
            aliasParser.parseSpokenWithHypotheses(utteranceId, hypotheses, matchContext, partials, asrWeight)
        }
    }

    private fun buildUtteranceId(): String {
        return "utt-${utteranceSequence.incrementAndGet()}"
    }

    /**
     * Update cached match context.
     */
    fun updateCachedMatchContext(context: MatchContext) {
        cachedMatchContext = context
    }

    /**
     * Get cached match context.
     */
    fun getCachedMatchContext(): MatchContext? = cachedMatchContext

    /**
     * Check if speech recognition is initialized.
     */
    fun isInitialized(): Boolean = speechInitialized

    /**
     * Flushes pending batched match log writes to SAF.
     */
    suspend fun flushMatchLogs() {
        if (::aliasParser.isInitialized) {
            aliasParser.flushLogs()
        }
    }

    /**
     * Cleanup resources.
     */
    fun cleanup() {
        try {
            if (::volumeKeyHandler.isInitialized) {
                volumeKeyHandler.unregister()
            }
        } catch (_: Exception) {}
        try {
            if (::speechRecognitionManager.isInitialized) {
                speechRecognitionManager.destroy()
            }
        } catch (_: Exception) {}
        try {
            if (::aliasParser.isInitialized) {
                aliasParser.close()
            }
        } catch (_: Exception) {}
    }

    /**
     * Build selected species map for speech recognition hints.
     */
    fun buildSelectedSpeciesMap(speciesMap: Map<String, String>): HashMap<String, String> {
        val selectedSpeciesMap = HashMap<String, String>(100)
        
        if (speciesMap.isEmpty()) {
            Log.w(TAG, "Species list is empty! Cannot build selectedSpeciesMap")
            return selectedSpeciesMap
        }

        for ((soortId, naam) in speciesMap) {
            selectedSpeciesMap[naam] = soortId
            selectedSpeciesMap[naam.lowercase(Locale.getDefault())] = soortId
        }

        if (::speechRecognitionManager.isInitialized) {
            speechRecognitionManager.setAvailableSpecies(selectedSpeciesMap)
        }

        return selectedSpeciesMap
    }
}
