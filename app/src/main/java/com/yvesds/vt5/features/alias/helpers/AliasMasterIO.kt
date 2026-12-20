package com.yvesds.vt5.features.alias.helpers

import android.content.Context
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import com.yvesds.vt5.core.opslag.SaFStorageHelper
import com.yvesds.vt5.features.alias.AliasIndex
import com.yvesds.vt5.features.alias.AliasMaster
import com.yvesds.vt5.features.alias.toAliasIndex
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream

/**
 * AliasMasterIO: Handles reading and writing of alias master files.
 * 
 * Responsibilities:
 * - Read alias_master.json from SAF (assets or binaries)
 * - Write alias_master.json to SAF assets
 * - Write CBOR cache to SAF binaries
 * - Coordinate internal cache updates
 * 
 * This centralizes all master file I/O operations.
 */
@OptIn(ExperimentalSerializationApi::class)
object AliasMasterIO {
    
    private const val TAG = "AliasMasterIO"
    private const val MASTER_FILE = "alias_master.json"
    private const val CBOR_FILE = "aliases_optimized.cbor.gz"
    private const val BINARIES = "binaries"
    private const val ASSETS = "assets"
    
    private val jsonPretty = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    data class WriteResult(
        val gzipSizeBytes: Long,
        val gzipSha256: String,
        val recordCount: Int,
        val speciesCount: Int,
        val aliasCount: Int,
        val wroteMasterSaf: Boolean,
        val wroteCborSaf: Boolean,
        val wroteBinSaf: Boolean = false
    )

    /**
     * Read alias_master.json from SAF assets directory.
     * Self-heals trailing garbage left behind by non-truncating SAF writes.
     * Returns null if not found or parse fails.
     */
    suspend fun readMasterFromAssets(
        context: Context,
        vt5RootDir: DocumentFile
    ): AliasMaster? = withContext(Dispatchers.IO) {
        try {
            val assetsDir = vt5RootDir.findFile(ASSETS)?.takeIf { it.isDirectory } ?: return@withContext null
            val masterDoc = assetsDir.findFile(MASTER_FILE)?.takeIf { it.isFile } ?: return@withContext null

            val json = context.contentResolver.openInputStream(masterDoc.uri)?.use {
                it.readBytes().toString(Charsets.UTF_8)
            }
            if (json.isNullOrBlank()) return@withContext null

            decodeOrRecoverMaster(
                context = context,
                doc = masterDoc,
                parentDir = assetsDir,
                rawJson = json,
                locationLabel = "assets/$MASTER_FILE"
            )
        } catch (ex: Exception) {
            Log.w(TAG, "readMasterFromAssets failed: ${ex.message}")
            null
        }
    }
    
    /**
     * Read alias_master.json from SAF binaries directory (legacy location).
     * Self-heals trailing garbage left behind by non-truncating SAF writes.
     * Returns null if not found or parse fails.
     */
    suspend fun readMasterFromBinaries(
        context: Context,
        vt5RootDir: DocumentFile
    ): AliasMaster? = withContext(Dispatchers.IO) {
        try {
            val binariesDir = vt5RootDir.findFile(BINARIES)?.takeIf { it.isDirectory } ?: return@withContext null
            val masterDoc = binariesDir.findFile(MASTER_FILE)?.takeIf { it.isFile } ?: return@withContext null

            val json = context.contentResolver.openInputStream(masterDoc.uri)?.use {
                it.readBytes().toString(Charsets.UTF_8)
            }
            if (json.isNullOrBlank()) return@withContext null

            decodeOrRecoverMaster(
                context = context,
                doc = masterDoc,
                parentDir = binariesDir,
                rawJson = json,
                locationLabel = "binaries/$MASTER_FILE"
            )
        } catch (ex: Exception) {
            Log.w(TAG, "readMasterFromBinaries failed: ${ex.message}")
            null
        }
    }

    private fun decodeOrRecoverMaster(
        context: Context,
        doc: DocumentFile,
        parentDir: DocumentFile,
        rawJson: String,
        locationLabel: String
    ): AliasMaster? {
        try {
            return jsonPretty.decodeFromString(AliasMaster.serializer(), rawJson)
        } catch (ex: Exception) {
            Log.w(TAG, "Failed to decode $locationLabel, attempting prefix recovery: ${ex.message}")
        }

        val candidate = extractFirstCompleteJsonObject(rawJson) ?: return null
        val recovered = runCatching {
            jsonPretty.decodeFromString(AliasMaster.serializer(), candidate)
        }.onFailure { ex ->
            Log.w(TAG, "Prefix recovery for $locationLabel failed: ${ex.message}")
        }.getOrNull() ?: return null

        val cleanJson = jsonPretty.encodeToString(AliasMaster.serializer(), recovered)
        val healed = AliasSafWriter.safeWriteTextToDocument(
            context = context,
            doc = doc,
            text = cleanJson,
            parentDir = parentDir,
            fileName = MASTER_FILE,
            mimeType = "application/json"
        )
        Log.i(
            TAG,
            "Self-healed $locationLabel (${rawJson.length} -> ${cleanJson.length} chars, ${recovered.species.size} species, persisted=$healed)"
        )
        return recovered
    }

    /**
     * Extracts the first balanced top-level JSON object `{ ... }` while respecting strings & escapes.
     * Recovers valid JSON files that have trailing bytes left over from non-truncating SAF writes.
     */
    private fun extractFirstCompleteJsonObject(raw: String): String? {
        val start = raw.indexOf('{')
        if (start < 0) return null

        var depth = 0
        var inString = false
        var escaped = false

        for (i in start until raw.length) {
            val ch = raw[i]
            if (inString) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == '"') {
                    inString = false
                }
            } else {
                when (ch) {
                    '"' -> inString = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) {
                            return raw.substring(start, i + 1)
                        }
                    }
                }
            }
        }
        return null
    }
    
    /**
     * Write alias_master.json and CBOR cache to SAF.
     * Also updates internal cache and writes exports copy.
     */
    suspend fun writeMasterAndCbor(
        context: Context,
        master: AliasMaster,
        vt5RootDir: DocumentFile,
        saf: SaFStorageHelper? = null
    ): WriteResult? = withContext(Dispatchers.IO) {
        try {
            var wroteMasterSaf = false

            // --- ASSETS: pretty JSON ---
            val assetsDir = vt5RootDir.findFile(ASSETS)?.takeIf { it.isDirectory } 
                ?: vt5RootDir.createDirectory(ASSETS)
            
            if (assetsDir == null) {
                Log.e(TAG, "writeMasterAndCbor: cannot access/create assets dir")
            } else {
                val existingMaster = assetsDir.findFile(MASTER_FILE)?.takeIf { it.isFile }
                var masterDoc = existingMaster
                
                if (masterDoc == null) {
                    masterDoc = runCatching { 
                        assetsDir.createFile("application/json", MASTER_FILE) 
                    }.getOrNull()
                }
                
                val prettyJson = jsonPretty.encodeToString(AliasMaster.serializer(), master)
                
                if (masterDoc != null) {
                    wroteMasterSaf = AliasSafWriter.safeWriteTextToDocument(
                        context = context,
                        doc = masterDoc,
                        text = prettyJson,
                        parentDir = assetsDir,
                        fileName = MASTER_FILE,
                        mimeType = "application/json"
                    )
                    if (!wroteMasterSaf) {
                        Log.w(TAG, "writeMasterAndCbor: writing master.json to assets failed; will fallback to internal cache")
                    } else {
                        Log.i(TAG, "writeMasterAndCbor: wrote $MASTER_FILE to ${masterDoc.uri} (${prettyJson.length} bytes)")
                    }
                } else {
                    Log.e(TAG, "writeMasterAndCbor: failed creating $MASTER_FILE in assets")
                }
            }
            
            // --- BINARIES: gzipped CBOR ---
            val binariesDir = vt5RootDir.findFile(BINARIES)?.takeIf { it.isDirectory } 
                ?: vt5RootDir.createDirectory(BINARIES)
            
            if (binariesDir == null) {
                Log.e(TAG, "writeMasterAndCbor: cannot access/create binaries dir")
                return@withContext null
            }
            
            val index = master.toAliasIndex()
            val cborBytes = Cbor.encodeToByteArray(AliasIndex.serializer(), index)
            
            val gzipped: ByteArray = ByteArrayOutputStream().use { baos ->
                GZIPOutputStream(baos).use { gzip ->
                    gzip.write(cborBytes)
                    gzip.finish()
                }
                baos.toByteArray()
            }
            
            val existingCbor = binariesDir.findFile(CBOR_FILE)?.takeIf { it.isFile }
            val cborDoc = existingCbor ?: runCatching {
                binariesDir.createFile("application/octet-stream", CBOR_FILE)
            }.getOrNull()
            var wroteCborSaf = false

            if (cborDoc != null) {
                wroteCborSaf = AliasSafWriter.safeWriteToDocument(
                    context = context,
                    doc = cborDoc,
                    data = gzipped,
                    parentDir = binariesDir,
                    fileName = CBOR_FILE,
                    mimeType = "application/octet-stream"
                )
                if (wroteCborSaf) {
                    Log.i(TAG, "writeMasterAndCbor: wrote $CBOR_FILE to ${cborDoc.uri} (${gzipped.size} bytes)")
                } else {
                    Log.w(TAG, "writeMasterAndCbor: failed writing $CBOR_FILE to binaries; will fallback to internal cache")
                }
            } else {
                Log.e(TAG, "writeMasterAndCbor: failed creating $CBOR_FILE in binaries")
            }
            
            // --- SERVERDATA: VT5BIN10 binary index (serverdata/alias_index.bin) ---
            val wroteBinSaf = AliasVT5BinWriter.writeToBinary(
                context = context,
                vt5RootDir = vt5RootDir,
                index = index,
                preEncodedCbor = cborBytes,
                preGzippedCbor = gzipped
            )

            // Always update internal cache so runtime uses latest index
            try {
                AliasIndexCache.write(context, index)
                Log.i(TAG, "Internal CBOR cache updated after writeMasterAndCbor")
            } catch (ex: Exception) {
                Log.w(TAG, "Failed to update internal cache after writeMasterAndCbor: ${ex.message}")
            }

            return@withContext WriteResult(
                gzipSizeBytes = gzipped.size.toLong(),
                gzipSha256 = sha256Hex(gzipped),
                recordCount = index.json.size,
                speciesCount = master.species.size,
                aliasCount = master.species.sumOf { it.aliases.size },
                wroteMasterSaf = wroteMasterSaf,
                wroteCborSaf = wroteCborSaf,
                wroteBinSaf = wroteBinSaf
            )

        } catch (ex: Exception) {
            Log.e(TAG, "writeMasterAndCbor failed: ${ex.message}", ex)
            null
        }
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }
}
