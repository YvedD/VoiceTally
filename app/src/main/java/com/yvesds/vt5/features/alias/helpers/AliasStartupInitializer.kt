package com.yvesds.vt5.features.alias.helpers

import android.content.Context
import android.util.Log
import androidx.core.content.edit
import androidx.documentfile.provider.DocumentFile
import com.yvesds.vt5.core.opslag.SaFStorageHelper
import com.yvesds.vt5.features.alias.AliasManager
import com.yvesds.vt5.features.speech.AliasMatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.Instant

/**
 * Rebuilds the SAF alias CBOR at every app startup from the authoritative SAF master,
 * persists metadata to SharedPreferences, and refreshes all in-memory alias consumers.
 */
object AliasStartupInitializer {
    private const val TAG = "AliasStartupInit"
    private const val PREFS_NAME = "vt5_prefs"

    const val PREF_ALIAS_CBOR_SIZE = "pref_alias_cbor_size"
    const val PREF_ALIAS_CBOR_SHA256 = "pref_alias_cbor_sha256"
    const val PREF_ALIAS_CBOR_BUILT_AT = "pref_alias_cbor_built_at"
    const val PREF_ALIAS_CBOR_RECORD_COUNT = "pref_alias_cbor_record_count"
    const val PREF_ALIAS_CBOR_SPECIES_COUNT = "pref_alias_cbor_species_count"
    const val PREF_ALIAS_CBOR_ALIAS_COUNT = "pref_alias_cbor_alias_count"
    const val PREF_ALIAS_CBOR_SOURCE = "pref_alias_cbor_source"

    data class StartupRefreshResult(
        val source: String,
        val gzipSizeBytes: Long,
        val gzipSha256: String,
        val recordCount: Int,
        val speciesCount: Int,
        val aliasCount: Int,
        val builtAtIso: String
    )

    private val startupMutex = Mutex()

    suspend fun rebuildAndWarmup(context: Context): StartupRefreshResult? = withContext(Dispatchers.IO) {
        startupMutex.withLock {
            val appContext = context.applicationContext
            val saf = SaFStorageHelper(appContext)
            val vt5Root = saf.getVt5DirIfExists() ?: run {
                Log.w(TAG, "VT5 root unavailable; skipping startup alias rebuild")
                return@withLock null
            }

            var source = "assets"
            var master = AliasMasterIO.readMasterFromAssets(appContext, vt5Root)

            // Als assets/alias_master.json ontbreekt of onherstelbaar is, probeer eerst binaries/alias_master.json
            // zodat gebruikersaliassen behouden blijven voordat een seed-reset ooit mag draaien.
            if (master == null) {
                val legacyMaster = AliasMasterIO.readMasterFromBinaries(appContext, vt5Root)
                if (legacyMaster != null) {
                    source = "binaries_legacy"
                    master = legacyMaster
                }
            }

            // Forceer hergeneratie uit species.json als master ontbreekt of ouder is dan versie 2.2,
            // maar behoud altijd bestaande user_field_training aliassen en maak een backup van een onleesbaar bestand!
            if (master == null || master.version != "2.2") {
                if (master == null) {
                    backupUnreadableMasterIfPresent(appContext, vt5Root)
                }

                val preservedUserAliases: Map<String, List<com.yvesds.vt5.features.alias.AliasData>> =
                    master?.species
                        ?.associate { sp ->
                            sp.speciesId to sp.aliases.filter { it.source == "user_field_training" }
                        }
                        ?.filterValues { it.isNotEmpty() }
                        .orEmpty()

                Log.i(TAG, "Hergeneratie van alias master uit species.json (versie update of ontbrekend, bewaarde user-soorten=${preservedUserAliases.size})...")
                runCatching {
                    AliasSeedGenerator.generateSeed(appContext, saf, vt5Root)
                }.onFailure {
                    Log.w(TAG, "AliasSeedGenerator.generateSeed mislukt bij opstarten: ${it.message}", it)
                }
                master = AliasMasterIO.readMasterFromAssets(appContext, vt5Root)

                if (master != null && preservedUserAliases.isNotEmpty()) {
                    val mergedSpecies = master.species.map { sp ->
                        val extras = preservedUserAliases[sp.speciesId].orEmpty()
                        if (extras.isEmpty()) {
                            sp
                        } else {
                            val existingNorms = sp.aliases.map { it.norm }.toSet()
                            val uniqueExtras = extras.filter { it.norm.isNotBlank() && it.norm !in existingNorms }
                            sp.copy(aliases = sp.aliases + uniqueExtras)
                        }
                    }
                    master = master.copy(
                        timestamp = Instant.now().toString(),
                        species = mergedSpecies
                    )
                }
            }

            if (master == null) {
                Log.w(TAG, "No alias master available for startup rebuild")
                return@withLock null
            }

            // Migration for existing installations: ensure direction species is present
            val updatedMaster = AliasManager.ensureDirectionSpecies(master)
            if (updatedMaster !== master) {
                Log.i(TAG, "Migrating master during startup: added direction species")
                master = updatedMaster
            }

            val writeResult = AliasMasterIO.writeMasterAndCbor(appContext, master, vt5Root, saf) ?: run {
                Log.w(TAG, "Startup alias rebuild failed while writing master/CBOR")
                return@withLock null
            }

            val builtAt = Instant.now().toString()
            appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit {
                putLong(PREF_ALIAS_CBOR_SIZE, writeResult.gzipSizeBytes)
                putString(PREF_ALIAS_CBOR_SHA256, writeResult.gzipSha256)
                putString(PREF_ALIAS_CBOR_BUILT_AT, builtAt)
                putInt(PREF_ALIAS_CBOR_RECORD_COUNT, writeResult.recordCount)
                putInt(PREF_ALIAS_CBOR_SPECIES_COUNT, writeResult.speciesCount)
                putInt(PREF_ALIAS_CBOR_ALIAS_COUNT, writeResult.aliasCount)
                putString(PREF_ALIAS_CBOR_SOURCE, source)
            }

            // Centralized loading via AliasManager. Other components (Repository, Matcher)
            // will update automatically via indexFlow.
            runCatching {
                AliasManager.ensureIndexLoadedSuspend(appContext, saf)
            }.onFailure {
                Log.w(TAG, "AliasManager.ensureIndexLoadedSuspend failed after startup rebuild: ${it.message}", it)
            }

            Log.i(
                TAG,
                "Startup alias rebuild completed from $source (records=${writeResult.recordCount}, gzipBytes=${writeResult.gzipSizeBytes})"
            )

            StartupRefreshResult(
                source = source,
                gzipSizeBytes = writeResult.gzipSizeBytes,
                gzipSha256 = writeResult.gzipSha256,
                recordCount = writeResult.recordCount,
                speciesCount = writeResult.speciesCount,
                aliasCount = writeResult.aliasCount,
                builtAtIso = builtAt
            )
        }
    }

    /**
     * Maakt een veilige kopie van een onleesbare `assets/alias_master.json` voordat
     * een seed-reset het bestand mag overschrijven, zodat gegevens nooit stilzwijgend verdwijnen.
     */
    private fun backupUnreadableMasterIfPresent(context: Context, vt5Root: DocumentFile) {
        try {
            val assetsDir = vt5Root.findFile("assets")?.takeIf { it.isDirectory } ?: return
            val existing = assetsDir.findFile("alias_master.json")?.takeIf { it.isFile } ?: return
            val rawBytes = context.contentResolver.openInputStream(existing.uri)?.use { it.readBytes() }
            if (rawBytes == null || rawBytes.isEmpty()) return

            val stamp = Instant.now().toString().replace(":", "-").replace(".", "-")
            val backupName = "alias_master.corrupt_$stamp.json"
            val backupDoc = assetsDir.createFile("application/json", backupName) ?: return
            val saved = AliasSafWriter.safeWriteToDocument(
                context = context,
                doc = backupDoc,
                data = rawBytes,
                parentDir = assetsDir,
                fileName = backupName,
                mimeType = "application/json"
            )
            Log.w(TAG, "Onleesbare alias_master.json veiliggesteld als $backupName (saved=$saved, bytes=${rawBytes.size})")
        } catch (ex: Exception) {
            Log.w(TAG, "Backup van onleesbare alias_master.json mislukt: ${ex.message}", ex)
        }
    }
}

