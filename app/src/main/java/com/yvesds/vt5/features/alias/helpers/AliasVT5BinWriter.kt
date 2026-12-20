@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package com.yvesds.vt5.features.alias.helpers

import android.content.Context
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import com.yvesds.vt5.features.alias.AliasIndex
import com.yvesds.vt5.features.serverdata.helpers.VT5Bin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.cbor.Cbor
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.GZIPOutputStream

/**
 * AliasVT5BinWriter: Schrijft een AliasIndex in VT5BIN10-formaat naar SAF serverdata/alias_index.bin.
 *
 * Hierdoor blijven alle vier alias-opslaglocaties 100% gesynchroniseerd:
 * 1) Interne cache (filesDir/aliases_optimized.cbor.gz)
 * 2) SAF serverdata/alias_index.bin (VT5BIN10, Kind.ALIAS_INDEX = 100u)
 * 3) SAF binaries/aliases_optimized.cbor.gz (CBOR + GZIP)
 * 4) SAF assets/alias_master.json (bron van waarheid)
 */
object AliasVT5BinWriter {

    private const val TAG = "AliasVT5BinWriter"
    private const val SERVERDATA = "serverdata"
    private const val ALIAS_BIN_FILE = "alias_index.bin"

    /**
     * Schrijf [index] als VT5BIN10 naar SAF serverdata/alias_index.bin.
     * Optioneel kunnen reeds gecodeerde [preEncodedCbor] en [preGzippedCbor] worden meegegeven
     * om dubbele serialisatie te vermijden.
     */
    suspend fun writeToBinary(
        context: Context,
        vt5RootDir: DocumentFile,
        index: AliasIndex,
        preEncodedCbor: ByteArray? = null,
        preGzippedCbor: ByteArray? = null
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            val serverdataDir = vt5RootDir.findFile(SERVERDATA)?.takeIf { it.isDirectory }
                ?: vt5RootDir.createDirectory(SERVERDATA)
                ?: run {
                    Log.w(TAG, "writeToBinary: cannot access/create serverdata dir")
                    return@withContext false
                }

            val cborBytes = preEncodedCbor ?: Cbor.encodeToByteArray(AliasIndex.serializer(), index)
            val gzipped = preGzippedCbor ?: ByteArrayOutputStream().use { baos ->
                GZIPOutputStream(baos).use { gzip ->
                    gzip.write(cborBytes)
                    gzip.finish()
                }
                baos.toByteArray()
            }

            val headerBytes = buildHeaderBytes(
                payloadLen = gzipped.size.toULong(),
                uncompressedLen = cborBytes.size.toULong(),
                recordCount = index.json.size.toUInt()
            )

            val fullBytes = ByteArray(headerBytes.size + gzipped.size)
            System.arraycopy(headerBytes, 0, fullBytes, 0, headerBytes.size)
            System.arraycopy(gzipped, 0, fullBytes, headerBytes.size, gzipped.size)

            val binDoc = serverdataDir.findFile(ALIAS_BIN_FILE)?.takeIf { it.isFile }
                ?: runCatching { serverdataDir.createFile("application/octet-stream", ALIAS_BIN_FILE) }.getOrNull()

            if (binDoc == null) {
                Log.w(TAG, "writeToBinary: failed creating $ALIAS_BIN_FILE in serverdata")
                return@withContext false
            }

            val wrote = AliasSafWriter.safeWriteToDocument(
                context = context,
                doc = binDoc,
                data = fullBytes,
                parentDir = serverdataDir,
                fileName = ALIAS_BIN_FILE,
                mimeType = "application/octet-stream"
            )
            if (wrote) {
                Log.i(TAG, "writeToBinary: wrote $ALIAS_BIN_FILE (${fullBytes.size} bytes, ${index.json.size} records)")
            } else {
                Log.w(TAG, "writeToBinary: failed writing $ALIAS_BIN_FILE")
            }
            wrote
        } catch (ex: Exception) {
            Log.w(TAG, "writeToBinary failed: ${ex.message}", ex)
            false
        }
    }

    private fun buildHeaderBytes(
        payloadLen: ULong,
        uncompressedLen: ULong,
        recordCount: UInt
    ): ByteArray {
        val buf = ByteBuffer.allocate(VT5Bin.HEADER_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(VT5Bin.MAGIC)
        buf.putShort(VT5Bin.HEADER_VERSION.toShort())
        buf.putShort(VT5Bin.Kind.ALIAS_INDEX.toShort())
        buf.put(VT5Bin.Codec.CBOR.toByte())
        buf.put(VT5Bin.Compression.GZIP.toByte())
        buf.putShort(0) // reserved16
        buf.putLong(payloadLen.toLong())
        buf.putLong(uncompressedLen.toLong())
        buf.putInt(recordCount.toInt())

        val bytes = buf.array()
        val crc = CRC32()
        crc.update(bytes, 0, 0x24)
        buf.putInt((crc.value and 0xFFFF_FFFF).toInt())
        return buf.array()
    }
}
