package com.yvesds.vt5.features.birdnet

import android.util.Log
import com.yvesds.vt5.VT5App
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * Modern BirdNET-GO SSE Client using Kotlin Flow & Channels.
 *
 * - Registreert `invokeOnCompletion { call.cancel() }` vóór `call.execute()` om socket-lekken te voorkomen.
 * - Parseert JSON en resolvet Nederlandse soortnamen op [Dispatchers.Default].
 * - Gebruikt `Channel.CONFLATED` + `.conflate().distinctUntilChanged()` voor Pending en `Channel.BUFFERED` voor Detection.
 */
object BirdNetSseClient {

    private const val TAG = "BirdNetSseClient"

    sealed class SseEvent {
        data object Connected : SseEvent()
        data class Detection(val detection: BirdNetDetection) : SseEvent()
        data class Pending(val detections: List<BirdNetPendingDetection>) : SseEvent()
        data object Heartbeat : SseEvent()
        data class ConnectionError(val message: String) : SseEvent()
    }

    sealed class SseStatusEvent {
        data object Connected : SseStatusEvent()
        data object Heartbeat : SseStatusEvent()
        data class ConnectionError(val message: String) : SseStatusEvent()
    }

    private val sseHttp: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    /**
     * Collects a single SSE connection split across three channels:
     * - Status events on [Channel.BUFFERED]
     * - Confirmed detections on [Channel.BUFFERED], parsed & name-resolved on [Dispatchers.Default]
     * - Pending ticker frames on [Channel.CONFLATED], conflated + distinctUntilChanged on [Dispatchers.Default]
     */
    suspend fun collectSplitStream(
        config: BirdNetConfig,
        onStatus: suspend (SseStatusEvent) -> Unit,
        onPending: suspend (List<BirdNetPendingDetection>) -> Unit,
        onDetection: suspend (BirdNetDetection) -> Unit
    ) = coroutineScope {
        val statusChannel = Channel<SseStatusEvent>(Channel.BUFFERED)
        val rawDetectionChannel = Channel<String>(Channel.BUFFERED)
        val rawPendingChannel = Channel<String>(Channel.CONFLATED)

        val detectionJob = launch(Dispatchers.Default) {
            rawDetectionChannel.receiveAsFlow()
                .mapNotNull { json ->
                    parseDetection(json)?.let { det ->
                        det.copy(
                            resolvedDutchName = BirdNetSpeciesResolver.resolveDutchName(
                                context = VT5App.instance,
                                scientificName = det.scientificName,
                                commonName = det.commonName
                            )
                        )
                    }
                }
                .collect { onDetection(it) }
        }

        val pendingJob = launch(Dispatchers.Default) {
            rawPendingChannel.receiveAsFlow()
                .conflate()
                .map { json ->
                    parsePendingDetections(json).map { pending ->
                        pending.copy(
                            resolvedDutchName = BirdNetSpeciesResolver.resolveDutchName(
                                context = VT5App.instance,
                                scientificName = pending.scientificName,
                                commonName = pending.commonName
                            )
                        )
                    }
                }
                .distinctUntilChanged()
                .collect { onPending(it) }
        }

        val statusJob = launch {
            statusChannel.receiveAsFlow().collect { status ->
                onStatus(status)
            }
        }

        val ioJob = launch(Dispatchers.IO) {
            Log.i(TAG, "Start BirdNET-GO split SSE stream: ${config.streamUrl}")
            val request = buildSseRequest(config)
            val call = sseHttp.newCall(request)
            val completionHandle = coroutineContext.job.invokeOnCompletion { call.cancel() }

            try {
                call.execute().use { response ->
                    if (!response.isSuccessful) {
                        Log.e(TAG, "SSE verbinding mislukt (HTTP ${response.code})")
                        try {
                            com.yvesds.vt5.core.opslag.ErrorLogger.logError(
                                VT5App.instance,
                                TAG,
                                "SSE verbinding mislukt (HTTP ${response.code})"
                            )
                        } catch (_: Exception) {}
                        statusChannel.trySend(SseStatusEvent.ConnectionError("HTTP ${response.code}"))
                        return@use
                    }

                    val body = response.body
                    if (body == null) {
                        Log.e(TAG, "SSE verbinding mislukt (Lege respons)")
                        try {
                            com.yvesds.vt5.core.opslag.ErrorLogger.logError(
                                VT5App.instance,
                                TAG,
                                "SSE verbinding mislukt (Lege respons)"
                            )
                        } catch (_: Exception) {}
                        statusChannel.trySend(SseStatusEvent.ConnectionError("Lege respons"))
                        return@use
                    }

                    Log.i(TAG, "SSE stream verbonden, luisteren naar events...")
                    val source = body.source()
                    var currentEventType = ""
                    val dataBuffer = StringBuilder()

                    while (isActive && !source.exhausted()) {
                        val line = source.readUtf8Line() ?: break
                        when {
                            line.startsWith("event:") -> {
                                currentEventType = line.removePrefix("event:").trim()
                            }
                            line.startsWith("data:") -> {
                                dataBuffer.append(line.removePrefix("data:").trim())
                            }
                            line.isEmpty() -> {
                                if (dataBuffer.isNotEmpty()) {
                                    val data = dataBuffer.toString()
                                    when (currentEventType) {
                                        "connected" -> statusChannel.trySend(SseStatusEvent.Connected)
                                        "heartbeat" -> statusChannel.trySend(SseStatusEvent.Heartbeat)
                                        "detection" -> rawDetectionChannel.trySend(data)
                                        "pending" -> rawPendingChannel.trySend(data)
                                    }
                                    dataBuffer.clear()
                                }
                                currentEventType = ""
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (isActive && !call.isCanceled()) {
                    Log.w(TAG, "SSE stream fout: ${e.message}")
                    statusChannel.trySend(SseStatusEvent.ConnectionError(e.message ?: "Stream fout"))
                }
            } finally {
                completionHandle.dispose()
                statusChannel.close()
                rawDetectionChannel.close()
                rawPendingChannel.close()
            }
        }

        ioJob.join()
        detectionJob.join()
        pendingJob.join()
        statusJob.join()
    }

    /**
     * Creates a Flow of SSE events from the BirdNET-GO server (kept for compatibility).
     */
    fun streamEvents(config: BirdNetConfig): Flow<SseEvent> = callbackFlow {
        Log.i(TAG, "Start BirdNET-GO SSE stream: ${config.streamUrl}")
        val request = buildSseRequest(config)
        val call = sseHttp.newCall(request)
        val completionHandle = coroutineContext.job.invokeOnCompletion { call.cancel() }

        try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    Log.e(TAG, "SSE verbinding mislukt (HTTP ${response.code})")
                    try {
                        com.yvesds.vt5.core.opslag.ErrorLogger.logError(
                            VT5App.instance,
                            TAG,
                            "SSE verbinding mislukt (HTTP ${response.code})"
                        )
                    } catch (_: Exception) {}
                    trySend(SseEvent.ConnectionError("HTTP ${response.code}"))
                    close()
                    return@callbackFlow
                }

                val body = response.body
                if (body == null) {
                    Log.e(TAG, "SSE verbinding mislukt (Lege respons)")
                    try {
                        com.yvesds.vt5.core.opslag.ErrorLogger.logError(
                            VT5App.instance,
                            TAG,
                            "SSE verbinding mislukt (Lege respons)"
                        )
                    } catch (_: Exception) {}
                    trySend(SseEvent.ConnectionError("Lege respons"))
                    close()
                    return@callbackFlow
                }

                Log.i(TAG, "SSE stream verbonden, luisteren naar events...")
                val source = body.source()
                var currentEventType = ""
                val dataBuffer = StringBuilder()

                while (isActive && !source.exhausted()) {
                    val line = source.readUtf8Line() ?: break

                    when {
                        line.startsWith("event:") -> {
                            currentEventType = line.removePrefix("event:").trim()
                        }
                        line.startsWith("data:") -> {
                            dataBuffer.append(line.removePrefix("data:").trim())
                        }
                        line.isEmpty() -> {
                            if (dataBuffer.isNotEmpty()) {
                                val event = dispatchEvent(currentEventType, dataBuffer.toString())
                                if (event != null) {
                                    if (event is SseEvent.Heartbeat) {
                                        Log.v(TAG, "SSE Heartbeat ontvangen")
                                    }
                                    trySend(event)
                                }
                                dataBuffer.clear()
                            }
                            currentEventType = ""
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isActive && !call.isCanceled()) {
                Log.w(TAG, "SSE stream fout: ${e.message}")
                trySend(SseEvent.ConnectionError(e.message ?: "Stream fout"))
            }
        } finally {
            completionHandle.dispose()
        }

        awaitClose {
            Log.d(TAG, "SSE stream afgesloten door collector")
            call.cancel()
        }
    }.flowOn(Dispatchers.IO)

    private fun buildSseRequest(config: BirdNetConfig): Request {
        return Request.Builder()
            .url(config.streamUrl)
            .addHeader("Accept", "text/event-stream")
            .addHeader("Cache-Control", "no-cache")
            .addHeader("Connection", "keep-alive")
            .build()
    }

    private fun dispatchEvent(eventType: String, data: String): SseEvent? {
        return when (eventType) {
            "connected" -> {
                Log.d(TAG, "SSE Connected event ontvangen")
                SseEvent.Connected
            }
            "detection" -> {
                Log.i(TAG, "SSE Nieuwe detectie ontvangen")
                parseDetection(data)?.let { SseEvent.Detection(it) }
            }
            "heartbeat" -> SseEvent.Heartbeat
            "pending" -> {
                // Alleen loggen als debug aanstaat om Logcat niet te overspoelen
                // Log.v(TAG, "SSE Pending detections ontvangen")
                SseEvent.Pending(parsePendingDetections(data))
            }
            else -> {
                Log.d(TAG, "SSE Onbekend event type: $eventType")
                null
            }
        }
    }

    /** Parse ruwe JSON van een SSE detection-event naar [BirdNetDetection]. */
    private fun parseDetection(json: String): BirdNetDetection? {
        return try {
            VT5App.json.decodeFromString(BirdNetDetection.serializer(), json)
        } catch (e: Exception) {
            Log.w(TAG, "Kan detectie niet parsen: ${e.message}")
            Log.d(TAG, "Ruwe JSON: $json")
            null
        }
    }

    private fun parsePendingDetections(json: String): List<BirdNetPendingDetection> {
        return try {
            val root = VT5App.json.parseToJsonElement(json)
            root.extractPendingDetections()
        } catch (e: Exception) {
            Log.w(TAG, "Kan pending-detecties niet parsen: ${e.message}")
            Log.d(TAG, "Ruwe pending JSON: $json")
            emptyList()
        }
    }

    private fun JsonElement.extractPendingDetections(): List<BirdNetPendingDetection> {
        return when (this) {
            is JsonArray -> mapNotNull { it.toPendingDetectionOrNull() }
            is JsonObject -> extractPendingFromObject()
            else -> emptyList()
        }
    }

    private fun JsonObject.extractPendingFromObject(): List<BirdNetPendingDetection> {
        listOf("pending", "detections", "items", "data")
            .firstNotNullOfOrNull { key ->
                (this[key] as? JsonArray)?.mapNotNull { it.toPendingDetectionOrNull() }
            }
            ?.let { return it }

        toPendingDetectionOrNull()?.let { return listOf(it) }

        return values.mapNotNull { value ->
            when (value) {
                is JsonObject -> value.toPendingDetectionOrNull()
                else -> null
            }
        }
    }

    private fun JsonElement.toPendingDetectionOrNull(): BirdNetPendingDetection? {
        val obj = this as? JsonObject ?: return null

        val scientificName = obj.stringValue("scientific_name", "scientificName")
        val commonName = obj.stringValue("common_name", "commonName")
        val confidence = obj.doubleValue("confidence")
        val hitCount = obj.intValue("hit_count", "hitCount", "count")
        val maxConfidence = obj.doubleValue("max_confidence", "maxConfidence", "best_confidence")

        if (scientificName.isBlank() && commonName.isBlank()) return null

        return BirdNetPendingDetection(
            scientificName = scientificName,
            commonName = commonName,
            confidence = confidence,
            hitCount = hitCount,
            maxConfidence = maxConfidence
        )
    }

    private fun JsonObject.stringValue(vararg keys: String): String {
        return keys.firstNotNullOfOrNull { key ->
            (this[key] as? JsonPrimitive)?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
        }.orEmpty()
    }

    private fun JsonObject.doubleValue(vararg keys: String): Double {
        return keys.firstNotNullOfOrNull { key ->
            (this[key] as? JsonPrimitive)?.doubleOrNull
        } ?: 0.0
    }

    private fun JsonObject.intValue(vararg keys: String): Int {
        return keys.firstNotNullOfOrNull { key ->
            (this[key] as? JsonPrimitive)?.intOrNull
        } ?: 0
    }
}
