package com.yvesds.vt5.features.telling

import android.content.Context
import android.util.Log
import androidx.core.content.edit
import com.yvesds.vt5.VT5App
import com.yvesds.vt5.net.ServerTellingDataItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.util.concurrent.ConcurrentHashMap

object UploadedObservationStateStore {
    private const val TAG = "UploadedObservationState"
    private const val PREFS_NAME = "vt5_prefs"
    private const val PREF_PREFIX = "pref_uploaded_observation_state_"

    private val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cacheByTellingId = ConcurrentHashMap<String, UploadedObservationState>()
    private val loadingTellingIds = ConcurrentHashMap.newKeySet<String>()
    private val EMPTY_STATE = UploadedObservationState()

    private val updatesFlow = MutableSharedFlow<String>(extraBufferCapacity = 16)

    @Serializable
    private data class UploadedObservationState(
        val fingerprintsByRecordId: Map<String, String> = emptyMap()
    )

    fun updates(): SharedFlow<String> = updatesFlow

    suspend fun warmUp(context: Context, tellingId: String) = withContext(Dispatchers.IO) {
        if (tellingId.isBlank() || cacheByTellingId.containsKey(tellingId)) return@withContext
        val loaded = loadStateFromDisk(context.applicationContext, tellingId) ?: EMPTY_STATE
        cacheByTellingId.putIfAbsent(tellingId, loaded)
    }

    fun replaceUploadedRecords(
        context: Context,
        tellingId: String,
        uploadedRecords: List<ServerTellingDataItem>
    ) {
        if (tellingId.isBlank()) return
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val state = UploadedObservationState(
            fingerprintsByRecordId = uploadedRecords
                .asSequence()
                .filter { it.idLocal.isNotBlank() }
                .associate { it.idLocal to fingerprintFor(it) }
        )

        cacheByTellingId[tellingId] = state

        runCatching {
            val encoded = VT5App.json.encodeToString(state)
            prefs.edit { putString(prefKey(tellingId), encoded) }
            updatesFlow.tryEmit(tellingId)
        }.onFailure { ex ->
            Log.w(TAG, "Kon uploaded-observation-state niet bewaren: ${ex.message}", ex)
        }
    }

    fun isCurrentRecordUploaded(
        context: Context,
        tellingId: String,
        record: ServerTellingDataItem
    ): Boolean {
        if (tellingId.isBlank() || record.idLocal.isBlank()) return false
        val state = cacheByTellingId[tellingId]
        if (state == null) {
            triggerAsyncWarmUp(context.applicationContext, tellingId)
            return false
        }
        if (state.fingerprintsByRecordId.isEmpty()) return false
        val uploadedFingerprint = state.fingerprintsByRecordId[record.idLocal] ?: return false
        return uploadedFingerprint == fingerprintFor(record)
    }

    private fun triggerAsyncWarmUp(appContext: Context, tellingId: String) {
        if (!loadingTellingIds.add(tellingId)) return
        storeScope.launch {
            try {
                if (cacheByTellingId.containsKey(tellingId)) return@launch
                val loaded = loadStateFromDisk(appContext, tellingId) ?: EMPTY_STATE
                val previous = cacheByTellingId.putIfAbsent(tellingId, loaded)
                if (previous == null && loaded.fingerprintsByRecordId.isNotEmpty()) {
                    updatesFlow.tryEmit(tellingId)
                }
            } finally {
                loadingTellingIds.remove(tellingId)
            }
        }
    }

    private fun loadStateFromDisk(context: Context, tellingId: String): UploadedObservationState? {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val encoded = prefs.getString(prefKey(tellingId), null).orEmpty()
        if (encoded.isBlank()) return null

        return runCatching {
            VT5App.json.decodeFromString<UploadedObservationState>(encoded)
        }.onFailure { ex ->
            Log.w(TAG, "Kon uploaded-observation-state niet laden: ${ex.message}", ex)
        }.getOrNull()
    }

    private fun prefKey(tellingId: String): String = "$PREF_PREFIX$tellingId"

    private fun fingerprintFor(record: ServerTellingDataItem): String {
        val normalized = TellingUploadCore.sanitizeRecordForUpload(record)
        return VT5App.json.encodeToString(ServerTellingDataItem.serializer(), normalized)
    }
}
