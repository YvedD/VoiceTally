package com.yvesds.vt5.features.telling

import android.app.Activity
import android.content.SharedPreferences
import android.os.SystemClock
import android.util.Log
import android.view.KeyEvent
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import com.yvesds.vt5.core.opslag.SaFStorageHelper
import com.yvesds.vt5.features.speech.AliasSpeechParser
import com.yvesds.vt5.features.speech.MatchContext
import com.yvesds.vt5.features.speech.MatchResult
import com.yvesds.vt5.features.speech.SpeechRecognitionManager
import com.yvesds.vt5.features.speech.VolumeKeyHandler
import kotlinx.coroutines.Dispatchers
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
        private const val VOLUME_KEY_DEBOUNCE_MS = 300L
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
    var onListeningStateChanged: ((SpeechRecognitionManager.ListeningState) -> Unit)? = null
    var onSpeechError: ((Int, String) -> Unit)? = null

    private val utteranceSequence = AtomicLong(0)
    @Volatile
    private var lastVolumeKeyTriggerAtMs: Long = 0L

    /**
     * Initialize speech recognition system.
     */
    fun initialize() {
        try {
            speechRecognitionManager = SpeechRecognitionManager(activity)

            // Stel listeners in VÓÓR initialize() zodat ongebruikte PhoneticIndex / AliasRepository-loads overgeslagen worden
            speechRecognitionManager.setOnHypothesesListener { hypotheses, partials ->
                val utteranceId = buildUtteranceId()
                onHypothesesReceived?.invoke(utteranceId, hypotheses, partials)
            }

            speechRecognitionManager.setOnRawResultListener { rawText ->
                onRawResult?.invoke(rawText)
            }

            speechRecognitionManager.setOnListeningStateListener { state ->
                onListeningStateChanged?.invoke(state)
            }

            speechRecognitionManager.setOnErrorListener { errorCode, message ->
                onSpeechError?.invoke(errorCode, message)
            }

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
            if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                volumeKeyHandler.register()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error initializing volume key handler", e)
        }
    }

    fun onHostResume() {
        if (::volumeKeyHandler.isInitialized) {
            volumeKeyHandler.register()
        }
    }

    fun onHostPause() {
        if (::volumeKeyHandler.isInitialized) {
            volumeKeyHandler.unregister()
        }
        if (speechInitialized && ::speechRecognitionManager.isInitialized) {
            speechRecognitionManager.stopListening()
        }
    }

    /**
     * Start listening for speech input.
     * Als SpeechRecognizer nog bezet/vastgelopen is, forceren we eerst forceStopNow() als escape.
     */
    fun startListening() {
        if (!speechInitialized || !::speechRecognitionManager.isInitialized) return
        if (speechRecognitionManager.isCurrentlyListening()) {
            speechRecognitionManager.forceStopNow()
        }
        speechRecognitionManager.startListening()
        onListeningStarted?.invoke()
    }

    /**
     * Handle key down events for volume key detection.
     */
    fun handleKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (!::volumeKeyHandler.isInitialized || !volumeKeyHandler.isVolumeUpEvent(keyCode)) {
            return false
        }
        if ((event?.repeatCount ?: 0) > 0) {
            return true
        }
        val now = SystemClock.elapsedRealtime()
        if (now - lastVolumeKeyTriggerAtMs < VOLUME_KEY_DEBOUNCE_MS) {
            return true
        }
        lastVolumeKeyTriggerAtMs = now
        startListening()
        return true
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
