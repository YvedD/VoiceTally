package com.yvesds.vt5.features.alias.helpers

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import java.io.FileNotFoundException
import java.io.OutputStream

/**
 * AliasSafWriter: Handles safe, truncating writes to SAF DocumentFiles.
 *
 * Uses mode "wt" (with "rwt" fallback) so overwriting an existing SAF file with
 * shorter content on Android 10+ never leaves corrupt trailing bytes behind.
 * If a provider still fails to truncate and parentDir + fileName are supplied,
 * falls back to delete + recreate.
 */
object AliasSafWriter {

    private const val TAG = "AliasSafWriter"

    /**
     * Opens an OutputStream in truncating write mode ("wt", fallback "rwt").
     */
    fun openTruncatingOutputStream(context: Context, uri: Uri): OutputStream? {
        return runCatching { context.contentResolver.openOutputStream(uri, "wt") }.getOrNull()
            ?: runCatching { context.contentResolver.openOutputStream(uri, "rwt") }.getOrNull()
    }

    /**
     * Safely write binary data to a DocumentFile with truncation verification.
     * Returns true if successful, false otherwise. Never throws exceptions.
     */
    fun safeWriteToDocument(
        context: Context,
        doc: DocumentFile?,
        data: ByteArray,
        parentDir: DocumentFile? = null,
        fileName: String? = null,
        mimeType: String = "application/octet-stream"
    ): Boolean {
        if (doc == null) return false

        return try {
            runCatching { doc.exists() }.getOrDefault(false)

            val wrotePrimary = writeBytesTruncating(context, doc.uri, data)
            if (wrotePrimary) {
                val actualLength = runCatching { doc.length() }.getOrDefault(-1L)
                if (actualLength < 0L || actualLength == data.size.toLong()) {
                    return true
                }
                Log.w(
                    TAG,
                    "safeWriteToDocument: length mismatch after wt/rwt (actual=$actualLength, expected=${data.size}) for ${doc.uri}"
                )
            }

            if (parentDir != null && !fileName.isNullOrBlank()) {
                return recreateAndWrite(context, doc, parentDir, fileName, mimeType, data)
            }

            wrotePrimary
        } catch (fnf: FileNotFoundException) {
            Log.w(TAG, "safeWriteToDocument FileNotFound for ${doc.uri}: ${fnf.message}")
            false
        } catch (sec: SecurityException) {
            Log.w(TAG, "safeWriteToDocument SecurityException for ${doc.uri}: ${sec.message}")
            false
        } catch (ex: Exception) {
            Log.w(TAG, "safeWriteToDocument failed for ${doc.uri}: ${ex.message}", ex)
            false
        }
    }

    private fun writeBytesTruncating(context: Context, uri: Uri, data: ByteArray): Boolean {
        val stream = openTruncatingOutputStream(context, uri) ?: run {
            Log.w(TAG, "writeBytesTruncating: openOutputStream returned null for $uri")
            return false
        }
        stream.use { os ->
            os.write(data)
            os.flush()
        }
        return true
    }

    private fun recreateAndWrite(
        context: Context,
        existingDoc: DocumentFile,
        parentDir: DocumentFile,
        fileName: String,
        mimeType: String,
        data: ByteArray
    ): Boolean {
        return try {
            runCatching { existingDoc.delete() }
            val recreated = parentDir.createFile(mimeType, fileName) ?: run {
                Log.w(TAG, "recreateAndWrite: failed recreating $fileName")
                return false
            }
            writeBytesTruncating(context, recreated.uri, data)
        } catch (ex: Exception) {
            Log.w(TAG, "recreateAndWrite failed for $fileName: ${ex.message}", ex)
            false
        }
    }

    /**
     * Safely write text to a DocumentFile (UTF-8) with truncation verification.
     */
    fun safeWriteTextToDocument(
        context: Context,
        doc: DocumentFile?,
        text: String,
        parentDir: DocumentFile? = null,
        fileName: String? = null,
        mimeType: String = "application/json"
    ): Boolean {
        return safeWriteToDocument(
            context = context,
            doc = doc,
            data = text.toByteArray(Charsets.UTF_8),
            parentDir = parentDir,
            fileName = fileName,
            mimeType = mimeType
        )
    }
}
