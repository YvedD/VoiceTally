package com.yvesds.vt5.features.alias

import android.content.Context
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import com.yvesds.vt5.core.opslag.SaFStorageHelper
import com.yvesds.vt5.features.alias.helpers.*
import com.yvesds.vt5.utils.TextUtils
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPOutputStream

/**
 * AliasManager.kt - REFACTORED with helper delegation
 *
 * Responsibilities:
 * - Coordinate alias operations across helpers
 * - Maintain in-memory index state via Flow
 * - Handle user alias additions
 * - Ensure index availability for AliasMatcher
 */

object AliasManager {

    private const val TAG = "AliasManager"

    /* FILE PATHS & CONSTANTS */
    private const val BINARIES = "binaries"
    private const val CURRENT_MASTER_VERSION = "2.2"
    const val SOURCE_USER_TRAINING = "user_field_training"

    /* INDEX LOAD SYNCHRONIZATION */
    private val indexLoadMutex = Mutex()
    @Volatile private var indexLoaded = false
    private val _indexFlow = MutableStateFlow<AliasIndex?>(null)
    val indexFlow: StateFlow<AliasIndex?> = _indexFlow

    /* MASTER WRITE SYNCHRONIZATION */
    private val masterWriteMutex = Mutex()

    data class UserAliasUpdateResult(
        val success: Boolean,
        val changed: Boolean,
        val skippedConflicts: List<String>
    )

    sealed class SingleAliasResult {
        data class Added(
            val alias: AliasData,
            val updatedMaster: AliasMaster,
            val movedFromSpeciesName: String? = null
        ) : SingleAliasResult()

        data class AlreadyExistsForSpecies(
            val existingText: String
        ) : SingleAliasResult()

        data class ConflictWithOtherSpecies(
            val ownerSpeciesId: String,
            val ownerSpeciesName: String,
            val ownerIsSeed: Boolean,
            val existingText: String
        ) : SingleAliasResult()

        data class Invalid(val reason: String) : SingleAliasResult()
        data class Error(val message: String) : SingleAliasResult()
    }

    sealed class RemoveAliasResult {
        data class Removed(
            val removedText: String,
            val updatedMaster: AliasMaster
        ) : RemoveAliasResult()

        data object NotFound : RemoveAliasResult()
        data object SeedProtected : RemoveAliasResult()
        data class Error(val message: String) : RemoveAliasResult()
    }

    sealed class BatchAddAliasesResult {
        data class Completed(
            val addedTexts: List<String>,
            val movedFromSpecies: Map<String, String>,
            val skippedAlreadyPresent: List<String>,
            val skippedSeedConflicts: List<String>,
            val skippedUserConflicts: List<String>,
            val updatedMaster: AliasMaster
        ) : BatchAddAliasesResult()

        data class NothingToAdd(
            val reason: String,
            val skippedAlreadyPresent: List<String> = emptyList(),
            val skippedSeedConflicts: List<String> = emptyList(),
            val skippedUserConflicts: List<String> = emptyList()
        ) : BatchAddAliasesResult()

        data class Error(val message: String) : BatchAddAliasesResult()
    }

    sealed class BatchRemoveAliasesResult {
        data class Removed(
            val removedTexts: List<String>,
            val updatedMaster: AliasMaster
        ) : BatchRemoveAliasesResult()

        data object NothingRemoved : BatchRemoveAliasesResult()
        data class Error(val message: String) : BatchRemoveAliasesResult()
    }

    /* INITIALIZATION: ensure SAF structure and optionally generate initial seed */
    suspend fun initialize(context: Context, saf: SaFStorageHelper): Boolean = withContext(Dispatchers.IO) {
        try {
            val vt5 = saf.getVt5DirIfExists()
            if (vt5 == null) {
                Log.e(TAG, "SAF VT5 root not set")
                return@withContext false
            }

            // Ensure binaries directory exists
            val binaries = vt5.findFile(BINARIES)?.takeIf { it.isDirectory } ?: vt5.createDirectory(BINARIES)
            if (binaries == null) {
                Log.e(TAG, "Cannot create binaries directory")
                return@withContext false
            }

            // Try to load existing master from assets
            var master = AliasMasterIO.readMasterFromAssets(context, vt5)
            if (master != null) {
                Log.i(TAG, "Loaded ${master.species.size} species from assets")
                
                // Ensure direction species is present for existing installations
                val updatedMaster = ensureDirectionSpecies(master)
                if (updatedMaster !== master) {
                    Log.i(TAG, "Migrating master: added direction species")
                    AliasMasterIO.writeMasterAndCbor(context, updatedMaster, vt5, saf)
                    master = updatedMaster
                }
                
                if (!AliasIndexCache.exists(context)) {
                    AliasMasterIO.writeMasterAndCbor(context, master, vt5, saf)
                }
                try { com.yvesds.vt5.features.speech.AliasMatcher.reloadIndex(context, saf) } catch (_: Exception) {}
                return@withContext true
            }

            // Fallback: try legacy location (binaries)
            var legacyMaster = AliasMasterIO.readMasterFromBinaries(context, vt5)
            if (legacyMaster != null) {
                // Ensure direction species is present
                val updatedMaster = ensureDirectionSpecies(legacyMaster)
                if (updatedMaster !== legacyMaster) {
                    Log.i(TAG, "Migrating legacy master: added direction species")
                    AliasMasterIO.writeMasterAndCbor(context, updatedMaster, vt5, saf)
                    legacyMaster = updatedMaster
                }

                if (!AliasIndexCache.exists(context)) {
                    AliasMasterIO.writeMasterAndCbor(context, legacyMaster, vt5, saf)
                }
                try { com.yvesds.vt5.features.speech.AliasMatcher.reloadIndex(context, saf) } catch (_: Exception) {}
                return@withContext true
            }

            // First install: generate seed from species.json
            AliasSeedGenerator.generateSeed(context, saf, vt5)

            return@withContext true

        } catch (ex: Exception) {
            Log.e(TAG, "Initialize failed: ${ex.message}", ex)
            return@withContext false
        }
    }

    suspend fun ensureIndexLoadedSuspend(
        context: Context,
        saf: SaFStorageHelper,
        forceReload: Boolean = false
    ) = withContext(Dispatchers.IO) {
        if (!forceReload && indexLoaded && _indexFlow.value != null) return@withContext

        indexLoadMutex.withLock {
            if (!forceReload && indexLoaded && _indexFlow.value != null) return@withLock

            val index = AliasIndexLoader.loadIndex(context, saf)
            if (index != null) {
                _indexFlow.value = index
                indexLoaded = true
                Log.i(TAG, "AliasIndex loaded (forceReload=$forceReload, records=${index.json.size})")
            } else if (!forceReload) {
                _indexFlow.value = null
                indexLoaded = false
            }
        }
    }

    /**
     * Publishes a freshly built AliasIndex atomically to indexFlow and AliasMatcher,
     * overwriting any stale cache loaded during startup.
     */
    suspend fun publishIndex(index: AliasIndex) = withContext(Dispatchers.Default) {
        indexLoadMutex.withLock {
            _indexFlow.value = index
            indexLoaded = true
        }
        runCatching {
            com.yvesds.vt5.features.speech.AliasMatcher.applyIndex(index)
        }.onFailure {
            Log.w(TAG, "AliasMatcher.applyIndex failed in publishIndex: ${it.message}", it)
        }
        Log.i(TAG, "AliasIndex published atomically (records=${index.json.size})")
    }

    /**
     * Get all unique species from the loaded alias index.
     */
    suspend fun getAllSpeciesFromIndex(context: Context, saf: SaFStorageHelper): Map<String, String> = withContext(Dispatchers.IO) {
        try {
            ensureIndexLoadedSuspend(context, saf)
            val index = _indexFlow.value ?: return@withContext emptyMap()
            
            val speciesMap = mutableMapOf<String, String>()
            for (record in index.json) {
                if (!speciesMap.containsKey(record.speciesid)) {
                    speciesMap[record.speciesid] = record.canonical
                }
            }
            speciesMap
        } catch (ex: Exception) {
            Log.e(TAG, "getAllSpeciesFromIndex failed: ${ex.message}")
            emptyMap()
        }
    }

    /**
     * Voegt één enkele user-alias atomair en gesynchroniseerd toe aan:
     * - SAF assets/alias_master.json
     * - SAF binaries/aliases_optimized.cbor.gz
     * - SAF serverdata/alias_index.bin (VT5BIN10)
     * - Interne cache (filesDir/aliases_optimized.cbor.gz)
     * - In-memory AliasManager.indexFlow + AliasMatcher
     *
     * Ondersteunt conflictcontrole en (indien [replaceConflictIfUserOwned] == true)
     * het veilig verplaatsen van een bestaande user-alias van een andere soort.
     */
    suspend fun addSingleUserAlias(
        context: Context,
        saf: SaFStorageHelper,
        speciesId: String,
        aliasText: String,
        canonical: String,
        tilename: String?,
        replaceConflictIfUserOwned: Boolean = false
    ): SingleAliasResult = withContext(Dispatchers.IO + NonCancellable) {
        try {
            val cleanedText = aliasText.trim().lowercase()
            val norm = TextUtils.normalizeLowerNoDiacritics(cleanedText)
            if (cleanedText.isBlank() || norm.isBlank()) {
                return@withContext SingleAliasResult.Invalid("Lege alias")
            }
            if (TextUtils.isFilterWord(norm)) {
                return@withContext SingleAliasResult.Invalid("Systeemwoord kan niet als alias")
            }
            if (com.yvesds.vt5.features.speech.NumberPatterns.isNumberWord(norm)) {
                return@withContext SingleAliasResult.Invalid("Een telwoord kan niet als vogelalias")
            }

            masterWriteMutex.withLock {
                val vt5 = saf.getVt5DirIfExists()
                    ?: return@withContext SingleAliasResult.Error("SAF VT5-map niet ingesteld")

                val rawMaster = AliasMasterIO.readMasterFromAssets(context, vt5)
                    ?: AliasMasterIO.readMasterFromBinaries(context, vt5)
                    ?: AliasMaster(CURRENT_MASTER_VERSION, Instant.now().toString(), emptyList())

                val master = ensureDirectionSpecies(rawMaster)
                val wasMigrated = master !== rawMaster
                val speciesMap = master.species.associateBy { it.speciesId }.toMutableMap()

                val targetEntry = speciesMap.getOrElse(speciesId) {
                    SpeciesEntry(
                        speciesId = speciesId,
                        canonical = canonical,
                        tilename = tilename?.takeIf { it.isNotBlank() },
                        aliases = emptyList()
                    ).also { speciesMap[speciesId] = it }
                }

                // 1) Al aanwezig bij dezelfde soort?
                val existingSame = targetEntry.aliases.firstOrNull { it.norm == norm }
                if (existingSame != null) {
                    if (wasMigrated) {
                        AliasMasterIO.writeMasterAndCbor(context, master, vt5, saf)
                    }
                    if (wasMigrated || _indexFlow.value?.json?.none { it.speciesid == speciesId && it.norm == norm } == true) {
                        publishIndex(master.toAliasIndex())
                    }
                    return@withContext SingleAliasResult.AlreadyExistsForSpecies(existingSame.text)
                }

                // 2) Conflict bij andere soort?
                var movedFromSpeciesName: String? = null
                for ((otherId, otherEntry) in speciesMap.toMap()) {
                    if (otherId == speciesId) continue
                    val conflicting = otherEntry.aliases.firstOrNull { it.norm == norm } ?: continue
                    val ownerIsSeed = conflicting.source != SOURCE_USER_TRAINING

                    if (ownerIsSeed || !replaceConflictIfUserOwned) {
                        return@withContext SingleAliasResult.ConflictWithOtherSpecies(
                            ownerSpeciesId = otherId,
                            ownerSpeciesName = otherEntry.canonical,
                            ownerIsSeed = ownerIsSeed,
                            existingText = conflicting.text
                        )
                    }

                    // Verplaats user-owned alias weg bij de vorige soort
                    val trimmedOtherAliases = otherEntry.aliases.filterNot {
                        it.norm == norm && it.source == SOURCE_USER_TRAINING
                    }
                    speciesMap[otherId] = otherEntry.copy(aliases = trimmedOtherAliases)
                    movedFromSpeciesName = otherEntry.canonical
                }

                // 3) Nieuwe alias opbouwen en invoegen
                val newAlias = generateAliasData(cleanedText, source = SOURCE_USER_TRAINING)
                speciesMap[speciesId] = targetEntry.copy(aliases = targetEntry.aliases + newAlias)

                val updatedMaster = master.copy(
                    version = CURRENT_MASTER_VERSION,
                    timestamp = Instant.now().toString(),
                    species = speciesMap.values.sortedBy { it.speciesId }
                )

                // Directe hotpatch voor onmiddellijke herkenning
                if (movedFromSpeciesName == null) {
                    runCatching {
                        com.yvesds.vt5.features.speech.AliasMatcher.addAliasHotpatch(
                            speciesId, cleanedText, targetEntry.canonical, targetEntry.tilename
                        )
                    }
                }

                // Atomair wegschrijven naar JSON + CBOR + BIN + interne cache
                val writeResult = AliasMasterIO.writeMasterAndCbor(context, updatedMaster, vt5, saf)
                if (writeResult == null || !writeResult.wroteMasterSaf) {
                    AliasCborRebuilder.scheduleRebuild(context, saf, immediate = true)
                    return@withContext SingleAliasResult.Error("Wegschrijven van alias_master.json naar SAF mislukt")
                }

                val updatedIndex = updatedMaster.toAliasIndex()
                _indexFlow.value = updatedIndex
                indexLoaded = true

                if (!writeResult.wroteCborSaf || !writeResult.wroteBinSaf) {
                    AliasCborRebuilder.scheduleRebuild(context, saf)
                }

                runCatching {
                    com.yvesds.vt5.features.speech.AliasMatcher.applyIndex(updatedIndex)
                }

                SingleAliasResult.Added(
                    alias = newAlias,
                    updatedMaster = updatedMaster,
                    movedFromSpeciesName = movedFromSpeciesName
                )
            }
        } catch (ex: Exception) {
            Log.e(TAG, "addSingleUserAlias failed: ${ex.message}", ex)
            SingleAliasResult.Error(ex.message ?: "Onbekende fout")
        }
    }

    /**
     * Verwijdert één user_field_training alias van een soort en werkt direct
     * JSON, CBOR, BIN, interne cache en in-memory matcher bij.
     * Seed-aliassen worden nooit verwijderd.
     */
    suspend fun removeSingleUserAlias(
        context: Context,
        saf: SaFStorageHelper,
        speciesId: String,
        aliasTextOrNorm: String
    ): RemoveAliasResult = withContext(Dispatchers.IO + NonCancellable) {
        try {
            val targetNorm = TextUtils.normalizeLowerNoDiacritics(aliasTextOrNorm.trim())
            if (targetNorm.isBlank()) return@withContext RemoveAliasResult.NotFound

            masterWriteMutex.withLock {
                val vt5 = saf.getVt5DirIfExists()
                    ?: return@withContext RemoveAliasResult.Error("SAF VT5-map niet ingesteld")

                val master = AliasMasterIO.readMasterFromAssets(context, vt5)
                    ?: AliasMasterIO.readMasterFromBinaries(context, vt5)
                    ?: return@withContext RemoveAliasResult.Error("Alias-master niet gevonden")

                val speciesMap = master.species.associateBy { it.speciesId }.toMutableMap()
                val entry = speciesMap[speciesId] ?: return@withContext RemoveAliasResult.NotFound

                val matchingUser = entry.aliases.firstOrNull {
                    it.source == SOURCE_USER_TRAINING &&
                        (it.norm == targetNorm || it.text.equals(aliasTextOrNorm.trim(), ignoreCase = true))
                }

                if (matchingUser == null) {
                    val matchingSeed = entry.aliases.firstOrNull {
                        it.norm == targetNorm || it.text.equals(aliasTextOrNorm.trim(), ignoreCase = true)
                    }
                    return@withContext if (matchingSeed != null) {
                        RemoveAliasResult.SeedProtected
                    } else {
                        RemoveAliasResult.NotFound
                    }
                }

                val updatedAliases = entry.aliases.filterNot {
                    it.source == SOURCE_USER_TRAINING &&
                        (it.norm == matchingUser.norm && it.text == matchingUser.text)
                }
                speciesMap[speciesId] = entry.copy(aliases = updatedAliases)

                val updatedMaster = master.copy(
                    version = CURRENT_MASTER_VERSION,
                    timestamp = Instant.now().toString(),
                    species = speciesMap.values.sortedBy { it.speciesId }
                )

                val writeResult = AliasMasterIO.writeMasterAndCbor(context, updatedMaster, vt5, saf)
                if (writeResult == null || !writeResult.wroteMasterSaf) {
                    AliasCborRebuilder.scheduleRebuild(context, saf, immediate = true)
                    return@withContext RemoveAliasResult.Error("Wegschrijven van alias_master.json na verwijderen mislukt")
                }

                val updatedIndex = updatedMaster.toAliasIndex()
                _indexFlow.value = updatedIndex
                indexLoaded = true

                if (!writeResult.wroteCborSaf || !writeResult.wroteBinSaf) {
                    AliasCborRebuilder.scheduleRebuild(context, saf)
                }

                runCatching {
                    com.yvesds.vt5.features.speech.AliasMatcher.applyIndex(updatedIndex)
                }

                RemoveAliasResult.Removed(
                    removedText = matchingUser.text,
                    updatedMaster = updatedMaster
                )
            }
        } catch (ex: Exception) {
            Log.e(TAG, "removeSingleUserAlias failed: ${ex.message}", ex)
            RemoveAliasResult.Error(ex.message ?: "Onbekende fout")
        }
    }

    /**
     * Voegt meerdere user_field_training aliassen in één atomaire batch-schrijfoperatie toe
     * aan [speciesId] (1× JSON + CBOR + BIN + interne cache + in-memory matcher).
     */
    suspend fun addMultipleUserAliases(
        context: Context,
        saf: SaFStorageHelper,
        speciesId: String,
        aliasTexts: List<String>,
        canonical: String,
        tilename: String?,
        replaceConflictIfUserOwned: Boolean = false
    ): BatchAddAliasesResult = withContext(Dispatchers.IO + NonCancellable) {
        try {
            val uniqueByNorm = linkedMapOf<String, String>()
            for (raw in aliasTexts) {
                val cleaned = raw.trim()
                val norm = TextUtils.normalizeLowerNoDiacritics(cleaned)
                if (cleaned.length >= 2 && norm.isNotBlank() && norm !in uniqueByNorm) {
                    uniqueByNorm[norm] = cleaned
                }
            }
            if (uniqueByNorm.isEmpty()) {
                return@withContext BatchAddAliasesResult.NothingToAdd("Geen geldige aliassen geselecteerd")
            }

            masterWriteMutex.withLock {
                val vt5 = saf.getVt5DirIfExists()
                    ?: return@withContext BatchAddAliasesResult.Error("SAF VT5-map niet ingesteld")

                val rawMaster = AliasMasterIO.readMasterFromAssets(context, vt5)
                    ?: AliasMasterIO.readMasterFromBinaries(context, vt5)
                    ?: return@withContext BatchAddAliasesResult.Error("Alias-master niet gevonden")

                val master = ensureDirectionSpecies(rawMaster)
                val wasMigrated = master !== rawMaster

                val speciesMap = master.species.associateBy { it.speciesId }.toMutableMap()
                var targetEntry = speciesMap[speciesId] ?: SpeciesEntry(
                    speciesId = speciesId,
                    canonical = canonical.ifBlank { speciesId },
                    tilename = tilename?.takeIf { it.isNotBlank() },
                    aliases = emptyList()
                ).also { speciesMap[speciesId] = it }

                val addedTexts = mutableListOf<String>()
                val movedFromSpecies = linkedMapOf<String, String>()
                val skippedAlreadyPresent = mutableListOf<String>()
                val skippedSeedConflicts = mutableListOf<String>()
                val skippedUserConflicts = mutableListOf<String>()

                for ((norm, cleanedText) in uniqueByNorm) {
                    val existingSame = targetEntry.aliases.firstOrNull { it.norm == norm }
                    if (existingSame != null) {
                        skippedAlreadyPresent.add(existingSame.text)
                        continue
                    }

                    var blockedByConflict = false
                    var movedFromName: String? = null
                    for ((otherId, otherEntry) in speciesMap.toMap()) {
                        if (otherId == speciesId) continue
                        val conflicting = otherEntry.aliases.firstOrNull { it.norm == norm } ?: continue
                        val ownerIsSeed = conflicting.source != SOURCE_USER_TRAINING

                        if (ownerIsSeed) {
                            skippedSeedConflicts.add("${conflicting.text} (${otherEntry.canonical})")
                            blockedByConflict = true
                            break
                        }
                        if (!replaceConflictIfUserOwned) {
                            skippedUserConflicts.add("${conflicting.text} (${otherEntry.canonical})")
                            blockedByConflict = true
                            break
                        }

                        val trimmedOther = otherEntry.aliases.filterNot {
                            it.norm == norm && it.source == SOURCE_USER_TRAINING
                        }
                        speciesMap[otherId] = otherEntry.copy(aliases = trimmedOther)
                        movedFromName = otherEntry.canonical
                    }

                    if (blockedByConflict) continue

                    val newAlias = generateAliasData(cleanedText, source = SOURCE_USER_TRAINING)
                    targetEntry = targetEntry.copy(aliases = targetEntry.aliases + newAlias)
                    speciesMap[speciesId] = targetEntry
                    addedTexts.add(newAlias.text)
                    if (movedFromName != null) {
                        movedFromSpecies[newAlias.text] = movedFromName
                    }
                }

                if (addedTexts.isEmpty()) {
                    if (wasMigrated) {
                        AliasMasterIO.writeMasterAndCbor(context, master, vt5, saf)
                    }
                    if (wasMigrated || (skippedAlreadyPresent.isNotEmpty() && _indexFlow.value?.json?.none { it.speciesid == speciesId } == true)) {
                        publishIndex(master.toAliasIndex())
                    }
                    val reason = when {
                        skippedSeedConflicts.isNotEmpty() -> "Geselecteerde alias(sen) zijn beschermde standaardnamen"
                        skippedUserConflicts.isNotEmpty() -> "Geselecteerde alias(sen) staan al bij een andere soort"
                        skippedAlreadyPresent.isNotEmpty() -> "Geselecteerde alias(sen) staan al op deze soort"
                        else -> "Geen wijzigingen om op te slaan"
                    }
                    return@withContext BatchAddAliasesResult.NothingToAdd(
                        reason = reason,
                        skippedAlreadyPresent = skippedAlreadyPresent,
                        skippedSeedConflicts = skippedSeedConflicts,
                        skippedUserConflicts = skippedUserConflicts
                    )
                }

                val updatedMaster = master.copy(
                    version = CURRENT_MASTER_VERSION,
                    timestamp = Instant.now().toString(),
                    species = speciesMap.values.sortedBy { it.speciesId }
                )

                val writeResult = AliasMasterIO.writeMasterAndCbor(context, updatedMaster, vt5, saf)
                if (writeResult == null || !writeResult.wroteMasterSaf) {
                    AliasCborRebuilder.scheduleRebuild(context, saf, immediate = true)
                    return@withContext BatchAddAliasesResult.Error("Wegschrijven van alias_master.json naar SAF mislukt")
                }

                val updatedIndex = updatedMaster.toAliasIndex()
                _indexFlow.value = updatedIndex
                indexLoaded = true

                if (!writeResult.wroteCborSaf || !writeResult.wroteBinSaf) {
                    AliasCborRebuilder.scheduleRebuild(context, saf)
                }

                runCatching {
                    com.yvesds.vt5.features.speech.AliasMatcher.applyIndex(updatedIndex)
                }

                BatchAddAliasesResult.Completed(
                    addedTexts = addedTexts,
                    movedFromSpecies = movedFromSpecies,
                    skippedAlreadyPresent = skippedAlreadyPresent,
                    skippedSeedConflicts = skippedSeedConflicts,
                    skippedUserConflicts = skippedUserConflicts,
                    updatedMaster = updatedMaster
                )
            }
        } catch (ex: Exception) {
            Log.e(TAG, "addMultipleUserAliases failed: ${ex.message}", ex)
            BatchAddAliasesResult.Error(ex.message ?: "Onbekende fout")
        }
    }

    /**
     * Verwijdert meerdere user_field_training aliassen van [speciesId] in één atomaire batch-write.
     * Seed-aliassen worden nooit verwijderd.
     */
    suspend fun removeMultipleUserAliases(
        context: Context,
        saf: SaFStorageHelper,
        speciesId: String,
        aliasTextsOrNorms: List<String>
    ): BatchRemoveAliasesResult = withContext(Dispatchers.IO + NonCancellable) {
        try {
            val targetNorms = aliasTextsOrNorms
                .map { TextUtils.normalizeLowerNoDiacritics(it.trim()) }
                .filter { it.isNotBlank() }
                .toSet()
            val targetTextsLower = aliasTextsOrNorms
                .map { it.trim().lowercase() }
                .filter { it.isNotBlank() }
                .toSet()
            if (targetNorms.isEmpty() && targetTextsLower.isEmpty()) {
                return@withContext BatchRemoveAliasesResult.NothingRemoved
            }

            masterWriteMutex.withLock {
                val vt5 = saf.getVt5DirIfExists()
                    ?: return@withContext BatchRemoveAliasesResult.Error("SAF VT5-map niet ingesteld")

                val master = AliasMasterIO.readMasterFromAssets(context, vt5)
                    ?: AliasMasterIO.readMasterFromBinaries(context, vt5)
                    ?: return@withContext BatchRemoveAliasesResult.Error("Alias-master niet gevonden")

                val speciesMap = master.species.associateBy { it.speciesId }.toMutableMap()
                val entry = speciesMap[speciesId] ?: return@withContext BatchRemoveAliasesResult.NothingRemoved

                val removedTexts = mutableListOf<String>()
                val remaining = ArrayList<AliasData>(entry.aliases.size)
                for (alias in entry.aliases) {
                    val isUserAlias = alias.source == SOURCE_USER_TRAINING
                    val matchesTarget = alias.norm in targetNorms || alias.text.trim().lowercase() in targetTextsLower
                    if (isUserAlias && matchesTarget) {
                        removedTexts.add(alias.text)
                    } else {
                        remaining.add(alias)
                    }
                }

                if (removedTexts.isEmpty()) {
                    return@withContext BatchRemoveAliasesResult.NothingRemoved
                }

                speciesMap[speciesId] = entry.copy(aliases = remaining)
                val updatedMaster = master.copy(
                    version = CURRENT_MASTER_VERSION,
                    timestamp = Instant.now().toString(),
                    species = speciesMap.values.sortedBy { it.speciesId }
                )

                val writeResult = AliasMasterIO.writeMasterAndCbor(context, updatedMaster, vt5, saf)
                if (writeResult == null || !writeResult.wroteMasterSaf) {
                    AliasCborRebuilder.scheduleRebuild(context, saf, immediate = true)
                    return@withContext BatchRemoveAliasesResult.Error("Wegschrijven van alias_master.json na verwijderen mislukt")
                }

                val updatedIndex = updatedMaster.toAliasIndex()
                _indexFlow.value = updatedIndex
                indexLoaded = true

                if (!writeResult.wroteCborSaf || !writeResult.wroteBinSaf) {
                    AliasCborRebuilder.scheduleRebuild(context, saf)
                }

                runCatching {
                    com.yvesds.vt5.features.speech.AliasMatcher.applyIndex(updatedIndex)
                }

                BatchRemoveAliasesResult.Removed(
                    removedTexts = removedTexts,
                    updatedMaster = updatedMaster
                )
            }
        } catch (ex: Exception) {
            Log.e(TAG, "removeMultipleUserAliases failed: ${ex.message}", ex)
            BatchRemoveAliasesResult.Error(ex.message ?: "Onbekende fout")
        }
    }

    /* ADD ALIAS (HOT-RELOAD, synchroon via addSingleUserAlias) */
    suspend fun addAlias(
        context: Context,
        saf: SaFStorageHelper,
        speciesId: String,
        aliasText: String,
        canonical: String,
        tilename: String?
    ): Boolean {
        return addSingleUserAlias(
            context = context,
            saf = saf,
            speciesId = speciesId,
            aliasText = aliasText,
            canonical = canonical,
            tilename = tilename,
            replaceConflictIfUserOwned = false
        ) is SingleAliasResult.Added
    }

    suspend fun forceRebuildCborNow(context: Context, saf: SaFStorageHelper) {
        AliasCborRebuilder.forceRebuild(context, saf)
    }

    suspend fun setUserAliasesForSpecies(
        context: Context,
        saf: SaFStorageHelper,
        speciesId: String,
        userAliases: List<String>
    ): UserAliasUpdateResult = withContext(Dispatchers.IO) {
        try {
            masterWriteMutex.withLock {
                val vt5 = saf.getVt5DirIfExists() ?: return@withContext UserAliasUpdateResult(false, false, emptyList())
                val master = AliasMasterIO.readMasterFromAssets(context, vt5)
                    ?: AliasMasterIO.readMasterFromBinaries(context, vt5)
                    ?: return@withContext UserAliasUpdateResult(false, false, emptyList())

                val speciesMap = master.species.associateBy { it.speciesId }.toMutableMap()
                val speciesEntry = speciesMap[speciesId] ?: return@withContext UserAliasUpdateResult(false, false, emptyList())

                val normOwner = mutableMapOf<String, String>()
                for (entry in master.species) {
                    for (alias in entry.aliases) {
                        if (alias.norm.isNotBlank()) {
                            normOwner.putIfAbsent(alias.norm, entry.speciesId)
                        }
                    }
                }

                val requested = linkedMapOf<String, String>()
                userAliases.forEach { raw ->
                    val cleanedRaw = raw.trim()
                    val norm = TextUtils.normalizeLowerNoDiacritics(cleanedRaw)
                    if (cleanedRaw.isNotBlank() && norm.isNotBlank()) {
                        requested.putIfAbsent(norm, cleanedRaw.lowercase())
                    }
                }

                val skipped = mutableListOf<String>()
                val allowed = mutableListOf<AliasData>()
                val nonUserAliases = speciesEntry.aliases.filter { it.source != "user_field_training" }
                val nonUserNorms = nonUserAliases.map { it.norm }.toSet()

                for ((norm, aliasText) in requested) {
                    val owner = normOwner[norm]
                    if (owner != null && owner != speciesId) {
                        skipped += aliasText
                        continue
                    }
                    if (norm in nonUserNorms) {
                        continue
                    }
                    allowed += generateAliasData(aliasText, source = "user_field_training").copy(timestamp = Instant.now().toString())
                }

                val updatedAliases = nonUserAliases + allowed
                val oldNorms = speciesEntry.aliases.map { it.norm }.toSet()
                val newNorms = updatedAliases.map { it.norm }.toSet()
                if (oldNorms == newNorms) {
                    return@withContext UserAliasUpdateResult(true, false, skipped)
                }

                speciesMap[speciesId] = speciesEntry.copy(aliases = updatedAliases)
                val updatedMaster = master.copy(
                    version = CURRENT_MASTER_VERSION,
                    timestamp = Instant.now().toString(),
                    species = speciesMap.values.sortedBy { it.speciesId }
                )

                val writeResult = AliasMasterIO.writeMasterAndCbor(context, updatedMaster, vt5, saf)
                if (writeResult == null) {
                    AliasCborRebuilder.scheduleRebuild(context, saf, immediate = true)
                    return@withContext UserAliasUpdateResult(false, false, skipped)
                }

                val updatedIndex = updatedMaster.toAliasIndex()
                _indexFlow.value = updatedIndex
                indexLoaded = true
                try {
                    com.yvesds.vt5.features.speech.AliasMatcher.applyIndex(updatedIndex)
                } catch (_: Exception) {}

                return@withContext UserAliasUpdateResult(true, true, skipped)
            }
        } catch (ex: Exception) {
            Log.e(TAG, "setUserAliasesForSpecies failed: ${ex.message}", ex)
            return@withContext UserAliasUpdateResult(false, false, emptyList())
        }
    }

    /**
     * Ensures that the reserved direction species (_DIR_RETURN_ and _DIR_LOCAL_) are present in the master.
     * Returns the updated master if changes were made, otherwise the original reference.
     */
    fun ensureDirectionSpecies(master: AliasMaster): AliasMaster {
        val additions = mutableListOf<SpeciesEntry>()

        if (master.species.none { it.speciesId == SPECIES_ID_DIR_RETURN }) {
            Log.i(TAG, "Injecting missing direction species (_DIR_RETURN_) into master")
            val aliases = DEFAULT_RETURN_SEED_ALIASES.map { generateAliasData(text = it, source = "seed_canonical") }
            additions.add(
                SpeciesEntry(
                    speciesId = SPECIES_ID_DIR_RETURN,
                    canonical = SPECIES_NAME_DIR_RETURN,
                    tilename = "Terug",
                    aliases = aliases
                )
            )
        }

        if (master.species.none { it.speciesId == SPECIES_ID_DIR_LOCAL }) {
            Log.i(TAG, "Injecting missing direction species (_DIR_LOCAL_) into master")
            val aliases = DEFAULT_LOCAL_SEED_ALIASES.map { generateAliasData(text = it, source = "seed_canonical") }
            additions.add(
                SpeciesEntry(
                    speciesId = SPECIES_ID_DIR_LOCAL,
                    canonical = SPECIES_NAME_DIR_LOCAL,
                    tilename = "Lokaal",
                    aliases = aliases
                )
            )
        }

        if (additions.isEmpty()) {
            return master
        }

        return master.copy(
            timestamp = Instant.now().toString(),
            species = (master.species + additions).sortedBy { it.speciesId }
        )
    }

    private fun generateAliasData(text: String, source: String = "seed_canonical"): AliasData {
        val cleaned = TextUtils.normalizeLowerNoDiacritics(text)
        val col = runCatching { com.yvesds.vt5.features.speech.ColognePhonetic.encode(cleaned) }.getOrNull() ?: ""
        val phon = runCatching { com.yvesds.vt5.features.speech.DutchPhonemizer.phonemize(cleaned) }.getOrNull() ?: ""

        return AliasData(
            text = text.trim().lowercase(),
            norm = cleaned,
            cologne = col,
            phonemes = phon,
            source = source,
            timestamp = if (source == SOURCE_USER_TRAINING) Instant.now().toString() else null
        )
    }
}