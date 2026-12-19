package com.yvesds.vt5.features.telling

import android.util.Log

/**
 * TegelBeheer.kt
 *
 * Doel:
 *  - Centraliseert alle logica rond 'tegels' (soorten/tiles): toevoegen, zoeken en tellen.
 *  - Houdt een eenvoudige in‑memory lijst bij en levert callbacks naar UI voor presentatiewijzigingen.
 *
 * Gebruik (kort):
 *  - Maak in TellingScherm een instance: val tegelBeheer = TegelBeheer(ui = object : TegelUi { ... })
 *  - Bij opstart: tegelBeheer.setTiles(initialListFromServer)
 *  - Bij ASR of handmatige wijziging: tegelBeheer.verhoogSoortAantal(soortId, delta)
 *  - UI implementatie ontvangt submitTiles(list) en rolt de adapter updates uit op Main thread.
 *
 * De tellers gebruiken semantische richtingen:
 *  - countMain: de hoofdrichting (record.aantal) - label is seizoensafhankelijk in UI
 *  - countReturn: de tegengestelde richting (record.aantalterug)
 */

private const val TAG = "TegelBeheer"

/**
 * Interface die de Activity (UI) implementeert om tegellijst updates te ontvangen.
 */
interface TegelUi {
    fun submitTiles(list: List<SoortTile>)
    fun onTileCountUpdated(soortId: String, newCount: Int) {}
}

/**
 * Lokaal model voor één tegel (soort).
 * Houdt de aantallen gescheiden bij:
 * - countMain: aantal in de hoofdrichting (record.aantal)
 * - countReturn: aantal in de tegengestelde richting (record.aantalterug)
 * De UI toont dynamisch de juiste labels (ZW/NO) gebaseerd op het seizoen.
 */
data class SoortTile(
    val soortId: String,
    val naam: String,
    val countMain: Int = 0,
    val countReturn: Int = 0
) {
    // Backwards compatible total count property
    val count: Int get() = countMain + countReturn
    val naamLower: String = naam.lowercase()
}

/**
 * TegelBeheer: beheer van de lijst met SoortTile objecten en eenvoudige mutatie-API.
 */
class TegelBeheer(private val ui: TegelUi) {

    private val tiles = mutableListOf<SoortTile>()
    private val lock = Any()
    private var dailyObservationCounts: Map<String, Int> = emptyMap()
    private var dynamicObservationSortingEnabled: Boolean = true

    fun setTiles(list: List<SoortTile>) {
        synchronized(lock) {
            tiles.clear()
            tiles.addAll(list)
            sortTilesLocked()
            ui.submitTiles(tiles.toList())
        }
    }

    fun setDailyObservationCounts(counts: Map<String, Int>) {
        synchronized(lock) {
            if (dailyObservationCounts == counts) return
            val previousOrder = tiles.map { it.soortId }
            dailyObservationCounts = counts.toMap()
            sortTilesLocked()
            val newOrder = tiles.map { it.soortId }
            if (previousOrder != newOrder) {
                ui.submitTiles(tiles.toList())
            }
        }
    }

    fun setDynamicObservationSortingEnabled(enabled: Boolean) {
        synchronized(lock) {
            dynamicObservationSortingEnabled = enabled
            sortTilesLocked()
            ui.submitTiles(tiles.toList())
        }
    }

    fun getTiles(): List<SoortTile> {
        synchronized(lock) {
            return tiles.toList()
        }
    }

    fun voegSoortToeIndienNodig(soortId: String, naam: String, initialCount: Int = 0): Boolean {
        synchronized(lock) {
            val exists = tiles.any { it.soortId == soortId }
            if (exists) return false
            
            // New observations always go to countMain
            val new = SoortTile(soortId = soortId, naam = naam, countMain = initialCount, countReturn = 0)
            
            tiles.add(new)
            sortTilesLocked()
            ui.submitTiles(tiles.toList())
            return true
        }
    }

    fun voegSoortToeIndienNodigReturn(soortId: String, naam: String, initialCount: Int = 0): Boolean {
        synchronized(lock) {
            val exists = tiles.any { it.soortId == soortId }
            if (exists) return false
            
            val new = SoortTile(soortId = soortId, naam = naam, countMain = 0, countReturn = initialCount)
            
            tiles.add(new)
            sortTilesLocked()
            ui.submitTiles(tiles.toList())
            return true
        }
    }

    fun voegSoortToe(soortId: String, naam: String, initialCount: Int = 0, mergeIfExists: Boolean = false) {
        synchronized(lock) {
            val idx = tiles.indexOfFirst { it.soortId == soortId }
            if (idx >= 0) {
                if (mergeIfExists) {
                    val current = tiles[idx]
                    val updated = current.copy(countMain = current.countMain + initialCount)
                    tiles[idx] = updated
                    ui.onTileCountUpdated(soortId, updated.count)
                    ui.submitTiles(tiles.toList())
                }
                return
            }
            
            val new = SoortTile(soortId = soortId, naam = naam, countMain = initialCount, countReturn = 0)
            
            tiles.add(new)
            sortTilesLocked()
            ui.submitTiles(tiles.toList())
        }
    }

    fun voegSoortToeReturn(soortId: String, naam: String, initialCount: Int = 0, mergeIfExists: Boolean = false) {
        synchronized(lock) {
            val idx = tiles.indexOfFirst { it.soortId == soortId }
            if (idx >= 0) {
                if (mergeIfExists) {
                    val current = tiles[idx]
                    val updated = current.copy(countReturn = current.countReturn + initialCount)
                    tiles[idx] = updated
                    ui.onTileCountUpdated(soortId, updated.count)
                    ui.submitTiles(tiles.toList())
                }
                return
            }
            
            val new = SoortTile(soortId = soortId, naam = naam, countMain = 0, countReturn = initialCount)
            
            tiles.add(new)
            sortTilesLocked()
            ui.submitTiles(tiles.toList())
        }
    }

    fun verhoogSoortAantal(soortId: String, delta: Int): Boolean {
        if (delta == 0) return true
        synchronized(lock) {
            val idx = tiles.indexOfFirst { it.soortId == soortId }
            if (idx == -1) {
                Log.w(TAG, "verhoogSoortAantal: soortId $soortId niet gevonden")
                return false
            }

            val cur = tiles[idx]
            val updated = cur.copy(countMain = cur.countMain + delta)

            tiles[idx] = updated
            ui.onTileCountUpdated(soortId, updated.count)
            ui.submitTiles(tiles.toList())
            return true
        }
    }

    // New: increase the return/opposite direction count for a tile
    fun verhoogSoortAantalReturn(soortId: String, delta: Int): Boolean {
        if (delta == 0) return true
        synchronized(lock) {
            val idx = tiles.indexOfFirst { it.soortId == soortId }
            if (idx == -1) {
                Log.w(TAG, "verhoogSoortAantalReturn: soortId $soortId niet gevonden")
                return false
            }

            val cur = tiles[idx]
            val updated = cur.copy(countReturn = cur.countReturn + delta)

            tiles[idx] = updated
            ui.onTileCountUpdated(soortId, updated.count)
            ui.submitTiles(tiles.toList())
            return true
        }
    }

    fun verhoogSoortAantalOfVoegToe(soortId: String, naamFallback: String, delta: Int): Int? {
        synchronized(lock) {
            val idx = tiles.indexOfFirst { it.soortId == soortId }
            if (idx == -1) {
                val initial = if (delta >= 0) delta else 0
                val new = SoortTile(soortId = soortId, naam = naamFallback, countMain = initial, countReturn = 0)
                
                tiles.add(new)
                sortTilesLocked()
                ui.submitTiles(tiles.toList())
                return initial
            } else {
                val cur = tiles[idx]
                val updated = cur.copy(countMain = cur.countMain + delta)
                
                tiles[idx] = updated
                ui.onTileCountUpdated(soortId, updated.count)
                ui.submitTiles(tiles.toList())
                return updated.count
            }
        }
    }

    fun buildSelectedSpeciesMap(): Map<String, String> {
        synchronized(lock) {
            val map = tiles.associate { it.soortId to it.naam }
            return map
        }
    }

    fun findIndexBySoortId(soortId: String): Int {
        synchronized(lock) {
            return tiles.indexOfFirst { it.soortId == soortId }
        }
    }

    fun findNaamBySoortId(soortId: String): String? {
        synchronized(lock) {
            return tiles.firstOrNull { it.soortId == soortId }?.naam
        }
    }
    
    /**
     * Recalculate tile counts from pending records.
     * Direct mapping - no season logic needed:
     * - record.aantal → countMain
     * - record.aantalterug → countReturn
     */
    fun recalculateCountsFromRecords(
        records: List<com.yvesds.vt5.net.ServerTellingDataItem>,
        pendingMainCounts: Map<String, Int> = emptyMap()
    ) {
        synchronized(lock) {
            val countMap = mutableMapOf<String, Pair<Int, Int>>()
            
            for (record in records) {
                val soortId = record.soortid
                val aantal = record.aantal.toIntOrNull() ?: 0
                val aantalterug = record.aantalterug.toIntOrNull() ?: 0
                
                val current = countMap[soortId] ?: Pair(0, 0)
                countMap[soortId] = Pair(current.first + aantal, current.second + aantalterug)
            }
            
            var changed = false
            for (i in tiles.indices) {
                val tile = tiles[i]
                val counts = countMap[tile.soortId] ?: Pair(0, 0)
                val mainTotal = counts.first + (pendingMainCounts[tile.soortId] ?: 0)
                if (tile.countMain != mainTotal || tile.countReturn != counts.second) {
                    tiles[i] = tile.copy(countMain = mainTotal, countReturn = counts.second)
                    changed = true
                }
            }
            
            if (changed) {
                ui.submitTiles(tiles.toList())
            }
        }
    }

    private fun sortTilesLocked() {
        if (dynamicObservationSortingEnabled) {
            tiles.sortWith(
                compareByDescending<SoortTile> { dailyObservationCounts[it.soortId] ?: 0 }
                    .thenBy { it.naamLower }
                    .thenBy { it.soortId }
            )
        } else {
            tiles.sortWith(compareBy<SoortTile> { it.naamLower }.thenBy { it.soortId })
        }
    }
}