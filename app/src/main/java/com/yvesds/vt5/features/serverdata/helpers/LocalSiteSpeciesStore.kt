@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package com.yvesds.vt5.features.serverdata.helpers

import android.content.Context
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import com.yvesds.vt5.core.opslag.AppDataStore
import com.yvesds.vt5.core.opslag.SaFStorageHelper
import com.yvesds.vt5.features.alias.helpers.AliasSafWriter
import com.yvesds.vt5.features.serverdata.model.ServerDataCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Beheert lokaal gegroeide telpostsoorten in `site_species.json` (+ eventuele `.bin`-kopieën).
 *
 * - Bewaart alle bestaande servervelden (`sortering`, `shortlist`, ...).
 * - Houdt een persistente lijst in `AppDataStore` bij zodat "Serverdata vernieuwen"
 *   lokaal bevestigde soorten niet overschrijdt.
 * - Werkt `ServerDataCache` O(1) in-memory bij zonder de hele cache te invalideren.
 */
object LocalSiteSpeciesStore {

    private const val TAG = "LocalSiteSpeciesStore"
    private const val SERVERDATA_DIR = "serverdata"
    private const val BINARIES_DIR = "binaries"
    private const val JSON_FILE = "site_species.json"
    private const val BIN_FILE = "site_species.bin"
    private const val DEFAULT_LOCAL_SORTERING = "999999"
    private const val DEFAULT_LOCAL_SHORTLIST = "1"
    private const val EMPTY_WRAPPER_JSON = "{\"json\":[]}"

    private val writeMutex = Mutex()
    private val jsonPretty by lazy { Json { prettyPrint = true; prettyPrintIndent = "  " } }
    private val jsonLenient by lazy { Json { ignoreUnknownKeys = true; isLenient = true } }

    /**
     * Voegt `(telpostId, soortId)` duurzaam toe aan `AppDataStore`, de in-memory cache,
     * `serverdata/site_species.json` en eventuele aanwezige `site_species.bin`-bestanden.
     */
    suspend fun addSpeciesForTelpost(
        context: Context,
        saf: SaFStorageHelper,
        telpostId: String?,
        soortId: String
    ): Boolean = withContext(Dispatchers.IO) {
        val tid = telpostId?.trim().orEmpty()
        val sid = soortId.trim()
        if (tid.isBlank() || sid.isBlank()) return@withContext false

        val appContext = context.applicationContext
        AppDataStore.addLocalSiteSpeciesPair(appContext, tid, sid)
        ServerDataCache.addLocalSiteSpeciesInMemory(tid, sid)

        writeMutex.withLock {
            val vt5 = saf.getVt5DirIfExists() ?: run {
                Log.w(TAG, "VT5 root unavailable; pair saved in DataStore/cache only ($tid|$sid)")
                return@withLock false
            }
            val serverdataDir = vt5.findFile(SERVERDATA_DIR)?.takeIf { it.isDirectory } ?: run {
                Log.w(TAG, "serverdata dir unavailable; pair saved in DataStore/cache only ($tid|$sid)")
                return@withLock false
            }

            val existingJsonDoc = serverdataDir.findFile(JSON_FILE)?.takeIf { it.isFile }
            val existingBinInServerdata = serverdataDir.findFile(BIN_FILE)?.takeIf { it.isFile }
            val binariesDir = vt5.findFile(BINARIES_DIR)?.takeIf { it.isDirectory }
            val existingBinInBinaries = binariesDir?.findFile(BIN_FILE)?.takeIf { it.isFile }

            val rawText = existingJsonDoc?.let { doc ->
                runCatching {
                    appContext.contentResolver.openInputStream(doc.uri)?.use {
                        it.readBytes().toString(Charsets.UTF_8)
                    }
                }.getOrNull()
            } ?: existingBinInServerdata?.let { readRawJsonFromVt5Bin(appContext, it) }
                ?: existingBinInBinaries?.let { readRawJsonFromVt5Bin(appContext, it) }
                ?: EMPTY_WRAPPER_JSON

            val allPairs = AppDataStore.getLocalSiteSpeciesPairs(appContext) + "$tid|$sid"
            val (mergedJson, changed) = mergeLocalPairsIntoJson(rawText, allPairs)

            if (changed || existingJsonDoc == null) {
                val jsonDoc = existingJsonDoc
                    ?: runCatching { serverdataDir.createFile("application/json", JSON_FILE) }.getOrNull()
                if (jsonDoc != null) {
                    val wroteJson = AliasSafWriter.safeWriteTextToDocument(
                        context = appContext,
                        doc = jsonDoc,
                        text = mergedJson,
                        parentDir = serverdataDir,
                        fileName = JSON_FILE,
                        mimeType = "application/json"
                    )
                    if (!wroteJson) {
                        Log.w(TAG, "Failed writing merged $JSON_FILE")
                    }
                } else {
                    Log.w(TAG, "Failed creating $JSON_FILE in $SERVERDATA_DIR")
                }

                if (existingBinInServerdata != null || existingBinInBinaries != null) {
                    val binBytes = encodeSiteSpeciesVt5Bin(mergedJson)
                    if (existingBinInServerdata != null) {
                        val wroteBin = AliasSafWriter.safeWriteToDocument(
                            context = appContext,
                            doc = existingBinInServerdata,
                            data = binBytes,
                            parentDir = serverdataDir,
                            fileName = BIN_FILE,
                            mimeType = "application/octet-stream"
                        )
                        if (!wroteBin) Log.w(TAG, "Failed updating $SERVERDATA_DIR/$BIN_FILE")
                    }
                    if (existingBinInBinaries != null) {
                        val wroteBin = AliasSafWriter.safeWriteToDocument(
                            context = appContext,
                            doc = existingBinInBinaries,
                            data = binBytes,
                            parentDir = binariesDir,
                            fileName = BIN_FILE,
                            mimeType = "application/octet-stream"
                        )
                        if (!wroteBin) Log.w(TAG, "Failed updating $BINARIES_DIR/$BIN_FILE")
                    }
                }

                Log.i(TAG, "Updated local site_species ($tid|$sid, changed=$changed)")
            }

            true
        }
    }

    /**
     * Merged ontbrekende lokale `"telpostId|soortId"`-paren in `rawJson` met behoud
     * van alle bestaande servervelden (`sortering`, `shortlist`, ...).
     *
     * @return Pair(resulterendeJson, gewijzigd)
     */
    fun mergeLocalPairsIntoJson(rawJson: String, localPairs: Set<String>): Pair<String, Boolean> {
        val parsedPairs = localPairs.mapNotNull { entry ->
            val parts = entry.split('|', limit = 2)
            if (parts.size != 2) return@mapNotNull null
            val tid = parts[0].trim()
            val sid = parts[1].trim()
            if (tid.isBlank() || sid.isBlank()) null else tid to sid
        }
        if (parsedPairs.isEmpty()) return rawJson to false

        val root = runCatching {
            if (rawJson.isBlank()) throw IllegalArgumentException("blank json")
            jsonLenient.parseToJsonElement(rawJson)
        }.getOrElse {
            buildJsonObject { put("json", JsonArray(emptyList())) }
        }

        val isWrappedObject = root is JsonObject && root["json"] is JsonArray
        val existingArray: JsonArray = when {
            isWrappedObject -> root["json"] as JsonArray
            root is JsonArray -> root
            else -> JsonArray(emptyList())
        }

        val existingKeys = HashSet<String>(existingArray.size)
        val mergedItems = ArrayList<JsonElement>(existingArray.size + parsedPairs.size)
        for (item in existingArray) {
            mergedItems.add(item)
            if (item is JsonObject) {
                val tid = item["telpostid"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                val sid = item["soortid"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                if (tid.isNotBlank() && sid.isNotBlank()) {
                    existingKeys.add("$tid|$sid")
                }
            }
        }

        var addedAny = false
        for ((tid, sid) in parsedPairs) {
            val key = "$tid|$sid"
            if (existingKeys.add(key)) {
                mergedItems.add(
                    buildJsonObject {
                        put("telpostid", tid)
                        put("soortid", sid)
                        put("sortering", DEFAULT_LOCAL_SORTERING)
                        put("shortlist", DEFAULT_LOCAL_SHORTLIST)
                    }
                )
                addedAny = true
            }
        }

        if (!addedAny) return rawJson to false

        val updatedRoot: JsonElement = if (isWrappedObject) {
            val rootObj = root as JsonObject
            JsonObject(rootObj.toMutableMap().apply { put("json", JsonArray(mergedItems)) })
        } else {
            JsonArray(mergedItems)
        }

        val pretty = jsonPretty.encodeToString(JsonElement.serializer(), updatedRoot)
        return pretty to true
    }

    /**
     * Codeert `site_species` JSON-tekst in VT5BIN10-formaat (`Kind.SITE_SPECIES`, JSON + GZIP).
     */
    fun encodeSiteSpeciesVt5Bin(jsonText: String): ByteArray {
        val jsonBytes = jsonText.toByteArray(Charsets.UTF_8)
        val gzBytes = ByteArrayOutputStream().use { baos ->
            GZIPOutputStream(baos).use { gz ->
                gz.write(jsonBytes)
                gz.finish()
            }
            baos.toByteArray()
        }

        val header = ByteBuffer.allocate(VT5Bin.HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(VT5Bin.MAGIC)
            putShort(VT5Bin.HEADER_VERSION.toShort())
            putShort(VT5Bin.Kind.SITE_SPECIES.toShort())
            put(VT5Bin.Codec.JSON.toByte())
            put(VT5Bin.Compression.GZIP.toByte())
            putShort(0) // reserved16
            putLong(gzBytes.size.toLong())
            putLong(jsonBytes.size.toLong())
            putInt(VT5Bin.RECORDCOUNT_UNKNOWN.toInt())
        }
        val headerBytes = header.array()
        val crc = CRC32().apply { update(headerBytes, 0, 0x24) }.value
        header.putInt((crc and 0xFFFF_FFFFL).toInt())

        return ByteArray(headerBytes.size + gzBytes.size).also { out ->
            System.arraycopy(headerBytes, 0, out, 0, headerBytes.size)
            System.arraycopy(gzBytes, 0, out, headerBytes.size, gzBytes.size)
        }
    }

    private fun readRawJsonFromVt5Bin(context: Context, binDoc: DocumentFile): String? {
        return runCatching {
            context.contentResolver.openInputStream(binDoc.uri)?.use { raw ->
                val headerBuf = ByteArray(VT5Bin.HEADER_SIZE)
                if (raw.readNBytes(headerBuf, 0, VT5Bin.HEADER_SIZE) != VT5Bin.HEADER_SIZE) return@use null
                val hdr = VT5Header.fromBytes(headerBuf) ?: return@use null
                if (!hdr.magic.contentEquals(VT5Bin.MAGIC)) return@use null
                if (hdr.datasetKind != VT5Bin.Kind.SITE_SPECIES || hdr.codec != VT5Bin.Codec.JSON) return@use null
                val payloadLen = hdr.payloadLen.toInt()
                if (payloadLen <= 0) return@use null
                val payload = raw.readNBytes(payloadLen)
                if (payload.size != payloadLen) return@use null
                val plain = if (hdr.compression == VT5Bin.Compression.GZIP) {
                    GZIPInputStream(ByteArrayInputStream(payload)).use { it.readBytes() }
                } else {
                    payload
                }
                plain.toString(Charsets.UTF_8)
            }
        }.getOrNull()
    }
}
