package com.yvesds.vt5.features.telling

import android.content.Context
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import com.yvesds.vt5.VT5App
import com.yvesds.vt5.core.opslag.SaFStorageHelper
import com.yvesds.vt5.features.serverdata.model.ServerDataCache
import com.yvesds.vt5.net.ServerTellingDataItem
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * TellingBackupManager: Handles backup operations for counting records.
 * 
 * Responsibilities:
 * - Writing record backups to SAF (Storage Access Framework)
 * - Writing record backups to internal storage (fallback)
 * - Writing envelope JSON files
 * - Writing audit/response files
 */
class TellingBackupManager(
    private val context: Context,
    private val safHelper: SaFStorageHelper
) {
    companion object {
        private const val TAG = "TellingBackupManager"
        private const val VT5_DIR = "VT5"
        private const val EXPORTS_DIR = "exports"
        const val JSON_ITEM_PREFIX = "JSON_ITEM: "
    }

    private val exportsDirLock = Any()
    @Volatile
    private var cachedExportsDir: DocumentFile? = null

    private fun getOrResolveExportsDir(): DocumentFile? {
        cachedExportsDir
            ?.takeIf { it.isDirectory && runCatching { it.exists() }.getOrDefault(false) }
            ?.let { return it }

        synchronized(exportsDirLock) {
            cachedExportsDir
                ?.takeIf { it.isDirectory && runCatching { it.exists() }.getOrDefault(false) }
                ?.let { return it }

            var vt5Dir: DocumentFile? = safHelper.getVt5DirIfExists()
            if (vt5Dir == null) {
                try { safHelper.ensureFolders() } catch (_: Exception) {}
                vt5Dir = safHelper.getVt5DirIfExists()
            }
            if (vt5Dir == null) {
                Log.w(TAG, "VT5 root folder not available via SAF")
                return null
            }

            val exportsDir = vt5Dir.findFile(EXPORTS_DIR)?.takeIf { it.isDirectory }
                ?: vt5Dir.createDirectory(EXPORTS_DIR)
            if (exportsDir == null) {
                Log.w(TAG, "Could not create/find exports dir in SAF")
                return null
            }

            cachedExportsDir = exportsDir
            return exportsDir
        }
    }

    private fun invalidateExportsDirCache() {
        cachedExportsDir = null
    }

    /**
     * Write a single record backup via SAF into Documents/VT5/exports.
     * Returns the created DocumentFile or null if failed.
     */
    fun writeRecordBackupSaf(tellingId: String, item: ServerTellingDataItem): DocumentFile? {
        try {
            val exportsDir = getOrResolveExportsDir() ?: return null

            val nowStr = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
            val filename = "${nowStr}_rec_${item.idLocal}.txt"
            
            val doc = exportsDir.createFile("text/plain", filename)
            if (doc == null) {
                invalidateExportsDirCache()
                Log.w(TAG, "Could not create record backup file via SAF: $filename")
                return null
            }

            val content = buildRecordBackupContent(tellingId, item)
            context.contentResolver.openOutputStream(doc.uri)?.use { out ->
                out.write(content.toByteArray(Charsets.UTF_8))
                out.flush()
            }

            return doc
        } catch (e: Exception) {
            invalidateExportsDirCache()
            Log.w(TAG, "writeRecordBackupSaf failed: ${e.message}", e)
            return null
        }
    }

    /**
     * Write a single record backup to internal storage as fallback.
     * Returns the absolute path or null if failed.
     */
    fun writeRecordBackupInternal(tellingId: String, item: ServerTellingDataItem): String? {
        try {
            val root = File(context.filesDir, "$VT5_DIR/$EXPORTS_DIR")
            if (!root.exists()) {
                root.mkdirs()
            }

            val nowStr = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
            val filename = "${nowStr}_rec_${item.idLocal}.txt"
            val file = File(root, filename)

            val content = buildRecordBackupContent(tellingId, item)
            writeTextAtomically(file, content)

            return file.absolutePath
        } catch (e: Exception) {
            Log.w(TAG, "writeRecordBackupInternal failed: ${e.message}", e)
            return null
        }
    }

    /**
     * Write pretty envelope JSON to SAF as "<timestamp>_count_<onlineid>.json".
     * Returns "saf:<uri>" or null if failed.
     */
    fun writePrettyEnvelopeToSaf(onlineId: String, prettyJson: String): String? {
        try {
            val exportsDir = getOrResolveExportsDir() ?: return null

            val nowStr = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val filename = "${nowStr}_count_$onlineId.json"
            
            val doc = exportsDir.createFile("application/json", filename)
            if (doc == null) {
                invalidateExportsDirCache()
                Log.w(TAG, "Could not create envelope file via SAF: $filename")
                return null
            }

            context.contentResolver.openOutputStream(doc.uri)?.use { out ->
                out.write(prettyJson.toByteArray(Charsets.UTF_8))
                out.flush()
            }

            return "saf:${doc.uri}"
        } catch (e: Exception) {
            invalidateExportsDirCache()
            Log.w(TAG, "writePrettyEnvelopeToSaf failed: ${e.message}", e)
            return null
        }
    }

    /**
     * Write pretty envelope JSON to internal storage as fallback.
     * Returns "internal:<path>" or null if failed.
     */
    fun writePrettyEnvelopeInternal(onlineId: String, prettyJson: String): String? {
        try {
            val root = File(context.filesDir, "$VT5_DIR/$EXPORTS_DIR")
            if (!root.exists()) {
                root.mkdirs()
            }

            val nowStr = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val filename = "${nowStr}_count_$onlineId.json"
            val file = File(root, filename)

            writeTextAtomically(file, prettyJson)

            return "internal:${file.absolutePath}"
        } catch (e: Exception) {
            Log.w(TAG, "writePrettyEnvelopeInternal failed: ${e.message}", e)
            return null
        }
    }

    /**
     * Write envelope response (audit) to SAF.
     * Returns path string or null if failed.
     */
    fun writeEnvelopeResponseToSaf(
        tellingId: String,
        envelopeJson: String,
        responseText: String
    ): String? {
        try {
            val exportsDir = getOrResolveExportsDir() ?: return null

            val nowStr = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val filename = "${nowStr}_audit_${tellingId}.txt"
            
            val doc = exportsDir.createFile("text/plain", filename)
            if (doc == null) {
                invalidateExportsDirCache()
                Log.w(TAG, "Could not create audit file via SAF: $filename")
                return null
            }

            val content = buildAuditContent(envelopeJson, responseText)
            context.contentResolver.openOutputStream(doc.uri)?.use { out ->
                out.write(content.toByteArray(Charsets.UTF_8))
                out.flush()
            }

            return "saf:${doc.uri}"
        } catch (e: Exception) {
            invalidateExportsDirCache()
            Log.w(TAG, "writeEnvelopeResponseToSaf failed: ${e.message}", e)
            return null
        }
    }

    /**
     * Write envelope response (audit) to internal storage as fallback.
     * Returns path string or null if failed.
     */
    fun writeEnvelopeResponseInternal(
        tellingId: String,
        envelopeJson: String,
        responseText: String
    ): String? {
        try {
            val root = File(context.filesDir, "$VT5_DIR/$EXPORTS_DIR")
            if (!root.exists()) {
                root.mkdirs()
            }

            val nowStr = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val filename = "${nowStr}_audit_${tellingId}.txt"
            val file = File(root, filename)

            val content = buildAuditContent(envelopeJson, responseText)
            writeTextAtomically(file, content)

            return "internal:${file.absolutePath}"
        } catch (e: Exception) {
            Log.w(TAG, "writeEnvelopeResponseInternal failed: ${e.message}", e)
            return null
        }
    }

    // Private helpers

    private fun buildRecordBackupContent(tellingId: String, item: ServerTellingDataItem): String {
        val prefs = context.getSharedPreferences("vt5_prefs", Context.MODE_PRIVATE)
        val storedTellingId = prefs.getString("pref_telling_id", "").orEmpty().trim()
        val onlineId = if (storedTellingId == tellingId.trim()) {
            prefs.getString("pref_online_id", "").orEmpty().trim()
        } else {
            ""
        }.ifBlank { "-" }

        val speciesName = runCatching {
            ServerDataCache.getCachedOrNull()?.speciesById?.get(item.soortid)?.soortnaam
        }.getOrNull().orEmpty().ifBlank { item.soortid }

        val epoch = item.tijdstip.toLongOrNull() ?: 0L
        val timestampDate = when {
            epoch > 9_999_999_999L -> Date(epoch)
            epoch > 0L -> Date(epoch * 1000L)
            else -> null
        }
        val readableTime = timestampDate?.let {
            SimpleDateFormat("MM/dd/yyyy HH:mm:ss", Locale.US).format(it)
        } ?: "-"

        val itemJson = runCatching {
            VT5App.json.encodeToString(ServerTellingDataItem.serializer(), item)
        }.getOrNull()
        val jsonLine = if (itemJson != null) "\n$JSON_ITEM_PREFIX$itemJson" else ""

        return """
            |Record Backup
            |TellingId: $tellingId
            |Onlineid: $onlineId
            |IdLocal: ${item.idLocal}
            |SoortId: ${item.soortid}
            |Soortnaam: $speciesName
            |Aantal: ${item.aantal}
            |Aantal terug: ${item.aantalterug}
            |Timestamp: ${item.tijdstip}
            |Tijd: $readableTime
            |GroupId: ${item.groupid}
            |---$jsonLine
            |Full Item: $item
        """.trimMargin()
    }

    private fun writeTextAtomically(file: File, content: String) {
        val parent = file.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val tmp = File(parent ?: context.filesDir, "${file.name}.tmp")
        FileOutputStream(tmp).use { out ->
            out.write(content.toByteArray(Charsets.UTF_8))
            out.flush()
            runCatching { out.fd.sync() }
        }
        if (!tmp.renameTo(file)) {
            tmp.copyTo(file, overwrite = true)
            tmp.delete()
        }
    }

    private fun buildAuditContent(envelopeJson: String, responseText: String): String {
        return """
            |=== Envelope JSON ===
            |$envelopeJson
            |
            |=== Server Response ===
            |$responseText
        """.trimMargin()
    }
}
