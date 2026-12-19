package com.yvesds.vt5.ai

import android.content.Context
import android.util.Log
import com.yvesds.vt5.VT5App
import com.yvesds.vt5.core.database.VoiceTallyDatabase
import com.yvesds.vt5.core.database.entities.AiLog
import com.yvesds.vt5.core.database.entities.TelpostLocatiesRoot
import com.yvesds.vt5.core.database.ui.SpeciesNameResolver
import com.yvesds.vt5.core.opslag.EffortManager
import com.yvesds.vt5.core.opslag.SaFStorageHelper
import com.yvesds.vt5.features.serverdata.model.ServerDataCache
import com.yvesds.vt5.utils.weather.Current
import com.yvesds.vt5.utils.weather.WeatherManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.util.*
import kotlin.math.*
import com.yvesds.vt5.core.opslag.AppDataStore

/**
 * AiInferenceEngine - Expert Deep Diagnostic & Live Corridor Edition.
 * Nu met Zelf-ontdekkende Krenten op basis van de ExpertKnowledgeBase.
 */
object AiInferenceEngine {
    private const val TAG = "AiInference"

    suspend fun getSuggesties(
        context: Context,
        cur: Current,
        hourOverride: Int? = null,
        providedRegBoost: Double? = null,
        useNeural: Boolean? = null
    ): AiSuggestieData = withContext(BsiDispatchers.Background) {
        Log.i(TAG, "=========================================================")
        Log.i(TAG, "START SCIENTIFIC AI ANALYSIS")
        
        val db = VoiceTallyDatabase.getDatabase(context)
        val dao = db.tellingDao()
        val saf = SaFStorageHelper(context)
        
        // Laad alle AI Kennis (JSON of Binair met Auto-Sync)
        val snapshot = try { ServerDataCache.getOrLoad(context) } catch (_: Exception) { null }
        val modelStore = ModelStore(context)
        val expertKB = loadExpertKnowledge(modelStore)

        val cal = Calendar.getInstance()
        val currentHour = hourOverride ?: cal.get(Calendar.HOUR_OF_DAY)
        cal.set(Calendar.HOUR_OF_DAY, currentHour); cal.set(Calendar.MINUTE, 0)
        val dayOfYear = cal.get(Calendar.DAY_OF_YEAR)
        val month = cal.get(Calendar.MONTH) + 1
        
        val loc = WeatherManager.getLastKnownLocation(context)
        val lat = loc?.latitude ?: 51.0
        val lon = loc?.longitude ?: 3.0
        
        val currentWindDeg = cur.windDirection10m ?: 0.0
        val currentWindLabel = WeatherManager.degTo16WindLabel(currentWindDeg)
        val currentTemp = (cur.temperature2m ?: 15.0).toFloat()

        // BEPAAL CLUSTER GEANKERD AAN DE HOOFDTELPOST (Eerste in JSON)
        val (cluster, activeHasSeaView) = withContext(Dispatchers.IO) {
            val jsonStr = saf.readTelpostMetadataJson() ?: "{}"
            val root = VT5App.json.decodeFromString<TelpostLocatiesRoot>(jsonStr)
            val primarySite = root.locaties.firstOrNull()
            val nearestSite = root.locaties
                .minByOrNull { calculateDistance(lat, lon, it.latitude, it.longitude) }
                ?.takeIf { calculateDistance(lat, lon, it.latitude, it.longitude) <= 2.5 }
                ?: primarySite
            val seaView = nearestSite?.let { SiteContextResolver.hasSeaView(it) }
                ?: SiteContextResolver.hasSeaView(lat, lon)
            val clusterIds = if (primarySite != null) {
                root.locaties.filter { calculateDistance(primarySite.latitude, primarySite.longitude, it.latitude, it.longitude) <= 35.0 }
                    .map { it.telpostid }
            } else {
                getLocalSiteCluster(saf, lat, lon)
            }
            Pair(clusterIds, seaView)
        }
        
        val phase = SolarTimeEngine.getSolarPhase(lat, lon, cal)

        // 1. LIVE REGIONALE CORRIDOR CHECK (Tenzij boost al gegeven is)
        val regBoost = providedRegBoost ?: getLiveCorridorBoost(month)

        // 2. Data ophalen: BSI 4.0 Dynamic Mining
        val effortHours = EffortManager.getClusterEffortHours(context, cluster ?: emptyList())
        
        // Bepaal venster grootte (BoI's krijgen 9 dagen, anderen 7)
        // Voor de initiële fetch gebruiken we 9 dagen om zeker te zijn
        val window = AiConfig.BOI_FLOATING_WINDOW_DAYS
        val dayStart = dayOfYear - (window / 2)
        val dayEnd = dayOfYear + (window / 2)

        // Weather Twin Mining: Zoek uren met exact dezelfde wind-signatuur (+/- 5.25 graden)
        // Omdat we in de DAO op Label matchen (N, NO), mappen we de huidige graden naar label
        val weatherTwins = dao.getWeatherTwinObservations(cluster ?: emptyList(), dayStart, dayEnd, currentWindLabel)
        
        // BSI 4.1: Haal wind-efficiëntie data op (alle windstreken in dit venster)
        val windStats = dao.getWindEfficiencyStats(cluster ?: emptyList(), dayStart, dayEnd)
            .groupBy { it.soortid }

        val profiles = dao.getSpeciesPhenologyProfile(dayStart, dayEnd, cluster ?: emptyList(), if (cluster == null) 0 else 1)
        
        val clusterIndices = dao.getSpeciesGigaBaseline(cluster ?: emptyList(), effortHours).associateBy { it.soortid }
        val primarySiteId = cluster?.firstOrNull() ?: ""
        val vaultEntries = try {
            val allVaults = dao.getAllPhenologyVaultEntries()
            allVaults.filter { it.clusterId == primarySiteId }.associateBy { it.speciesId }
                .ifEmpty { allVaults.associateBy { it.speciesId } }
        } catch (_: Exception) { emptyMap() }

        // Neural model: probeer labels en model te laden en maak één predictie voor de huidige context
        val effectiveUseNeural = if (useNeural != null) {
            useNeural
        } else {
            // Read runtime override from DataStore (default true)
            try { AppDataStore.isUseNeuralInference(context) } catch (e: Exception) { AiConfig.USE_NEURAL_INFERENCE }
        }
        Log.i(TAG, "Neural inference enabled (effective): $effectiveUseNeural")

        // Daily-analysis based weighting: read runtime override and compute species weights if enabled
        val effectiveUseDailyWeights = try { AppDataStore.isUseDailyAnalysisWeights(context) } catch (e: Exception) { AiConfig.USE_DAILY_ANALYSIS_WEIGHTS }
        var dailySpeciesWeights: Map<String, Float> = emptyMap()
        if (effectiveUseDailyWeights) {
            try {
                val preparer = TrainingDataPreparer(context)
                dailySpeciesWeights = preparer.computeSpeciesWeightsFromDailyAnalysis()
                Log.i(TAG, "Computed daily-analysis species weights: ${dailySpeciesWeights.size} entries")
            } catch (e: Exception) {
                Log.w(TAG, "Failed to compute daily-analysis weights: ${e.message}")
                dailySpeciesWeights = emptyMap()
            }
        }
        val modelLabels = modelStore.loadModelLabels()
        var neuralPredictions: FloatArray? = null
        if (!modelLabels.isNullOrEmpty() && effectiveUseNeural) {
            try {
                val primaryClusterId = cluster?.firstOrNull() ?: "default"
                val neural = modelStore.loadNeuralEngineForCluster(primaryClusterId, modelLabels.size)
                val siteId = cluster?.firstOrNull()
                val preparer = TrainingDataPreparer(context)
                val epochSec = cal.timeInMillis / 1000L
                val features = preparer.buildFeatureVectorForContext(
                    epoch = epochSec,
                    telpostId = siteId,
                    temperature = cur.temperature2m,
                    windDeg = cur.windDirection10m,
                    windForce = cur.windSpeed10m,
                    cloudCover = null,
                    hpa = cur.pressureMsl,
                    precipitationFlag = null
                )
                neuralPredictions = neural.predict(features)
                Log.i(TAG, "Neural integration: loaded model with ${neuralPredictions.size} outputs.")
            } catch (e: Exception) {
                Log.w(TAG, "Neural integration failed: ${e.message}")
            }
        }

        // 3. Score berekening
        val scoredList = profiles.mapNotNull { p ->
            val speciesData = snapshot?.speciesById?.get(p.soortid)
            val latin = speciesData?.latin
            val name = speciesData?.soortnaam ?: SpeciesNameResolver.getName(context, p.soortid)
            
            if (name.lowercase().contains("spec.") || 
                name.lowercase().contains("onbekend") || 
                name.contains("/")) return@mapNotNull null
            
            val guild = SpeciesGuildMapper.getGuildByLatin(latin)
            if (guild == SpeciesGuildMapper.Guild.OTHER) return@mapNotNull null
            val strategy = guild.strategy

            // BSI 5.2 Fenologisch Seizoensveto & Pionier/Nakomer Detectie:
            val vault = vaultEntries[p.soortid]
            val seasonalBph = (vault?.getBphForDay(dayOfYear) ?: 0f).toDouble()

            if (seasonalBph < 0.0001) {
                Log.d(TAG, "PHENOLOGY VETO: ${p.soortid} ($name) is out of season on day $dayOfYear (BpH=$seasonalBph)")
                return@mapNotNull null
            }

            val isPioneer = seasonalBph in 0.0001..0.0099
            val pioneerLabel = if (isPioneer) {
                val giga = clusterIndices[p.soortid]
                val peakAutumn = giga?.peakDay2 ?: 280
                val peakSpring = giga?.peakDay1 ?: 130
                if (dayOfYear > peakAutumn) {
                    "❄️ Extreem Late Nakomer"
                } else if (dayOfYear < peakSpring) {
                    "🌱 Vroege Seizoenspionier"
                } else {
                    "🌱 Seizoenspionier"
                }
            } else null

            // BSI 5.4: Micro-Biotoop Zicht-op-Zee Veto for Strict Pelagics:
            // Gebruikt expliciete is_pelagic metadata indien ingesteld, anders d_kust <= 2.0 km.
            if (SpeciesGuildMapper.isStrictPelagic(latin) && !activeHasSeaView) {
                Log.d(TAG, "SEA-VIEW VETO: ${p.soortid} ($name) requires Zicht-op-Zee (is_pelagic=false)")
                return@mapNotNull null
            }

            // BSI 4.0: BoI Check & Window
            val totalObs = clusterIndices[p.soortid]?.activePosts ?: 0
            val isBoI = totalObs < AiConfig.BOI_THRESHOLD_OBSERVATIONS
            
            // F1: Massa (Log) - Geoptimaliseerd voor BSI 4.0
            val fMassaRaw = log10(p.count.toDouble().coerceAtLeast(1.0))
            val fMassa = 1.0 + (fMassaRaw * 0.4)
            
            // BSI 4.1: Wind-Efficiency Ratio (Dynamisch & Gradueel)
            val speciesWindData = windStats[p.soortid]
            val currentWindCount = speciesWindData?.find { it.windLabel == currentWindLabel }?.count ?: 0L
            val bestWindCount = speciesWindData?.maxOfOrNull { it.count } ?: 1L
            
            // De ratio: hoe goed is de wind van vandaag t.o.v. de beste wind voor deze soort?
            // We gebruiken een kleine ondergrens (0.01) om totale uitsluiting te voorkomen tenzij veto
            val efficiencyRatio = (currentWindCount.toDouble() / bestWindCount.toDouble()).coerceIn(0.01, 1.0)
            
            // F2: High-Precision Wind-DNA (BSI 4.0: 5.25 graden tolerantie)
            val histWindDeg = parseWindLabelToDegrees(p.mainWind) ?: currentWindDeg
            val diff = abs(currentWindDeg - histWindDeg)
            val normalizedDiff = if (diff > 180) 360 - diff else diff
            
            // Scherpe kwadratische afstraffing buiten de 5.25 graden
            val fWind = if (normalizedDiff <= AiConfig.WIND_TOLERANCE_DEGREES) {
                1.8 // Volle bak match
            } else {
                max(0.1, 1.8 * exp(-(normalizedDiff * normalizedDiff) / 400.0))
            }
            
            // F3: Special / Remarkable / BoI Boost
            var fSpecial = 1.0
            val isKrent = (expertKB?.discoveredKrenten?.contains(p.soortid) == true || 
                          expertKB?.pinnedSpecies?.contains(p.soortid) == true) &&
                          expertKB?.excludedSpecies?.contains(p.soortid) != true

            if (p.isRemarkable == 1) fSpecial = 4.5 // Verhoogd in 4.0
            else if (isKrent || isBoI) fSpecial = 3.0 // BoI krijgt meer gewicht
            
            // F4: Tijd & Strategie - Nu met "Temporal Blueprinting" voor dag-totalen
            var fTime = 1.0
            val bft = WeatherManager.msToBeaufort(cur.windSpeed10m)
            
            // BSI 4.0: Temporal Blueprinting (Gouden Mal)
            val hourlyProfile = expertKB?.hourlyProfiles?.get(p.soortid)
            val blueprintFactor = hourlyProfile?.getOrNull(currentHour) ?: -1f
            
            val targetHour = p.avgHour ?: 10f
            val hourDiff = abs(currentHour - targetHour)
            
            when (strategy) {
                SpeciesGuildMapper.FlightStrategy.THERMAL -> {
                    if (currentHour < 9 || currentHour > 18 || phase == SolarTimeEngine.SolarPhase.NIGHT || bft >= 6) fTime = 0.0001
                    else fTime = 0.5 + ((currentTemp - 10.0).coerceIn(0.1, 10.0) / 10.0)
                }
                SpeciesGuildMapper.FlightStrategy.ACTIVE -> {
                    if (phase == SolarTimeEngine.SolarPhase.NIGHT && guild != SpeciesGuildMapper.Guild.PELAGICS) fTime = 0.01 
                    else {
                        fTime = if (blueprintFactor >= 0) blueprintFactor.toDouble() * 2.0
                                else exp(-(hourDiff * hourDiff) / 40.0)
                    }
                }
                SpeciesGuildMapper.FlightStrategy.VISMIG -> {
                    if (phase == SolarTimeEngine.SolarPhase.NIGHT) fTime = 0.0001
                    else {
                        fTime = if (blueprintFactor >= 0) blueprintFactor.toDouble() * 2.5
                                else exp(-(hourDiff * hourDiff) / 25.0)
                    }
                }
            }

            // BSI 4.0: 72-uurs Corridor Correlation voor BoI's
            var boiCorridorFactor = 1.0
            if (isBoI) {
                // Hier zouden we de historische corridor condities vergelijken
                // Voor nu implementeren we een placeholder die de corridor-druk van de laatste 72u meeweegt
                boiCorridorFactor = 1.0 + (regBoost * 0.5) 
            }

            // F5: Local Wind Gatekeeper (The Veto)
            var fGatekeeper = 1.0
            val isOffShore = currentWindLabel in listOf("O","OZO","ZO","ZZO","Z")
            val isOnShore = currentWindLabel in listOf("NW","WNW","W","ZW","NNW")
            
            if (guild == SpeciesGuildMapper.Guild.PELAGICS) {
                if (isOffShore) fGatekeeper = 0.001 
                else if (isOnShore) {
                    // BSI 4.1: Exponentiële boost bij harde aanlandige wind
                    fGatekeeper = if (bft >= AiConfig.EFFICIENCY_BOOST_PELAGIC_BFT) {
                        2.0 * (1.0 + (bft - 4) * 0.5)
                    } else 2.0
                }
            } else if (guild in listOf(SpeciesGuildMapper.Guild.RAPTORS_ACTIVE, SpeciesGuildMapper.Guild.RAPTORS_THERMAL, SpeciesGuildMapper.Guild.PASSERINES, SpeciesGuildMapper.Guild.HERONS)) {
                // BSI 4.1: Coastal Landvogel Veto
                if (AiConfig.IS_COASTAL_SITE && isOnShore) {
                    fGatekeeper = if (bft >= 4) 0.1 else 0.4
                } else if (currentWindLabel in listOf("O", "ONO", "NO")) {
                    fGatekeeper = 1.5
                }
            }

            // BSI 4.0: Weather Twin Bonus
            // Als de soort voorkomt in de weatherTwins lijst, verhogen we de score
            val twinCount = weatherTwins.filter { it.soortid == p.soortid }.sumOf { it.count }
            val fTwin = 1.0 + (log10(twinCount.toDouble().coerceAtLeast(1.0)) * 0.5)

            // BSI 5.3: Seizoensgebonden Corridor Trigger Boost (Vorst-migratie in najaar/winter vs. Stuwtrek in voorjaar)
            var seasonalCorridorTriggerFactor = 1.0
            val isAutumnSeason = month in 7..11
            if (isAutumnSeason) {
                // Najaar/Winter: Vorst-migratie & koudfront trigger
                if (SpeciesGuildMapper.isFrostMigrationResponsive(guild) && (regBoost > 0.2 || (cur.temperature2m ?: 10.0) <= 2.0)) {
                    seasonalCorridorTriggerFactor = 1.8
                }
            } else {
                // Voorjaar: Stuwtrek trigger bij Z-ZO-O winden in Zuid-Europa
                val isStuwWind = currentWindLabel in listOf("Z", "ZZO", "ZO", "OZO", "O", "ONO")
                if (SpeciesGuildMapper.isSpringStuwtrekResponsive(guild) && (regBoost > 0.2 || isStuwWind)) {
                    seasonalCorridorTriggerFactor = 1.8
                }
            }

            // BSI 4.1 & 5.3: Finale aggregatie met Efficiency Ratio & Seizoens-Corridor Trigger
            val total = fMassa * fWind * fSpecial * fTime * fGatekeeper * fTwin * boiCorridorFactor * efficiencyRatio * seasonalCorridorTriggerFactor * (1.0 + regBoost)

            // Apply daily-analysis weight (if available) as multiplicative factor so real reconstructed days influence the score
            var combinedScore = total
            try {
                val rawDaily = dailySpeciesWeights[p.soortid] ?: 1.0f
                val dailyW = rawDaily.coerceAtLeast(0.1f).coerceAtMost(AiConfig.DAILY_ANALYSIS_WEIGHT_MAX).toDouble()
                if (dailyW != 1.0) {
                    combinedScore = combinedScore * dailyW
                    Log.d(TAG, "DAILY-WEIGHT: ${p.soortid} weight=${String.format(Locale.US, "%.3f", dailyW)}")
                }
            } catch (e: Exception) {
                Log.w(TAG, "Daily weight application failed: ${e.message}")
            }

            // Neural boost: als we een voorspelling hebben, map species-id naar label-index en pas een multiplicatieve factor toe
            try {
                if (neuralPredictions != null && modelLabels != null) {
                    val idx = modelLabels.indexOf(p.soortid)
                    if (idx >= 0 && idx < neuralPredictions.size) {
                        val prob = neuralPredictions[idx].toDouble()
                        val nnFactor = 1.0 + (AiConfig.NEURAL_INTEGRATION_WEIGHT * prob)
                        combinedScore = combinedScore * nnFactor
                        Log.d(TAG, "NN BOOST: ${p.soortid} prob=${String.format(Locale.US, "%.4f", prob)} factor=${String.format(Locale.US, "%.3f", nnFactor)}")
                    }
                }
            } catch (_: Exception) { /* best-effort */ }

            Log.d(TAG, "RAW BSI 5.2: %-20s | BASE:%5.2f | COMBINED:%5.2f | BpH_d:%.4f".format(
                name, total, combinedScore, seasonalBph))

            val displayNorm = if (seasonalBph > 0.0) seasonalBph.toFloat() else (clusterIndices[p.soortid]?.clusterIndex ?: 0f)
            ScoredSpecies(p.soortid, name, combinedScore, guild, displayNorm, isPioneer, pioneerLabel)
        }

        // 4. Gilde selectie & Krenten-Highlights
        val finalResults = mutableListOf<VogelSuggestie>()
        val rareHighlights = mutableListOf<VogelSuggestie>()
        val idealScore = 5.0 

        // Take top-N per guild (configurable)
        SpeciesGuildMapper.Guild.entries.filter { it != SpeciesGuildMapper.Guild.OTHER }.forEach { guild ->
            val winners = scoredList.filter { it.guild == guild }.sortedByDescending { it.score }.take(AiConfig.GUILD_TOP_N)
            winners.forEach { w ->
                val bpH = (w.expectedIndex ?: 1f).toDouble()
                val bayesProb = BayesianScoringEngine.calculatePosteriorProbability(
                    priorBaselineBph = bpH,
                    windMatchFactor = 1.0,
                    efficiencyRatio = 1.0,
                    specialBoost = 1.0,
                    timeMatchFactor = 1.0,
                    gatekeeperFactor = 1.0,
                    twinFactor = 1.0,
                    corridorBoost = regBoost,
                    dailyWeight = 1.0,
                    neuralProb = null,
                    tensorFactor = null
                )
                val probRaw = (min(98, (min(0.98, w.score / idealScore) * 100).toInt() + bayesProb / 2))
                
                // FEEDBACK CORRECTIE via JSON
                val avgRating = AiFeedbackManager.getCorrectionFactor(context, w.soortid, currentWindLabel)
                val prob = (probRaw * (0.5f + avgRating * 0.5f)).toInt() 

                // BSI 4.1: Dynamic Quality Cutoff (Drempelwaarde)
                if (prob >= AiConfig.MIN_BSI_QUALITY_THRESHOLD || w.isPioneer) {
                    val latin = snapshot?.speciesById?.get(w.soortid)?.latin
                    val suggestion = VogelSuggestie(
                        guildName = guild.displayName, 
                        soortnaam = w.soortnaam, 
                        kans = prob, 
                        soortid = w.soortid,
                        latinName = latin,
                        expectedIndex = w.expectedIndex,
                        isPioneer = w.isPioneer,
                        pioneerLabel = w.pioneerLabel
                    )
                    finalResults.add(suggestion)

                    // EXTRA: KRENTEN & PIONIER HIGHLIGHTS ("Uitkijken voor")
                    val isKrentHighlight = (expertKB?.discoveredKrenten?.contains(w.soortid) == true || 
                                          expertKB?.pinnedSpecies?.contains(w.soortid) == true ||
                                          w.isPioneer) &&
                                          expertKB?.excludedSpecies?.contains(w.soortid) != true
                    
                    if (guild.isSpecial || isKrentHighlight) {
                        Log.i(TAG, "HIGHLIGHT FOUND: ${w.soortnaam} (${prob}%) [Pioneer: ${w.isPioneer}]")
                        rareHighlights.add(suggestion)
                    }
                }
            }
        }

        Log.i(TAG, "FINISH: ${finalResults.size} suggesties, ${rareHighlights.size} highlights.")
        Log.i(TAG, "=========================================================")

        logForecast(context, db, cur, currentHour, phase, finalResults)

        return@withContext AiSuggestieData(
            guildResults = finalResults.sortedByDescending { it.kans },
            rareHighlights = rareHighlights.sortedByDescending { it.kans }.take(AiConfig.BOI_TOP_N),
            weerBeschrijving = "$currentWindLabel-wind / ${WeatherManager.msToBeaufort(cur.windSpeed10m)}bft"
        )
    }

    private suspend fun logForecast(
        context: Context, 
        db: VoiceTallyDatabase, 
        cur: Current, 
        hour: Int, 
        phase: SolarTimeEngine.SolarPhase,
        results: List<VogelSuggestie>
    ) {
        try {
            val conditionJson = org.json.JSONObject().apply {
                put("temp", cur.temperature2m)
                put("wind", WeatherManager.degTo16WindLabel(cur.windDirection10m))
                put("h", hour)
                put("phase", phase.name)
            }.toString()

            val suggestionsJson = org.json.JSONObject().apply {
                val list = org.json.JSONArray()
                results.forEach {
                    val item = org.json.JSONObject()
                    item.put("id", it.soortid)
                    item.put("name", it.soortnaam)
                    item.put("prob", it.kans)
                    item.put("guild", it.guildName)
                    list.put(item)
                }
                put("items", list)
            }.toString()

            val prefs = context.getSharedPreferences("vt5_prefs", Context.MODE_PRIVATE)
            val currentTellingId = prefs.getString("pref_telling_id", "manual") ?: "manual"

            db.tellingDao().insertAiLog(com.yvesds.vt5.core.database.entities.AiLog(
                tellingid = currentTellingId,
                type = "scientific_v2",
                requestContext = conditionJson,
                suggestions = suggestionsJson
            ))
        } catch (_: Exception) {}
    }

    private fun loadExpertKnowledge(modelStore: ModelStore): ExpertKnowledgeBase? {
        return modelStore.loadExpertKnowledge()
    }

    suspend fun getLiveCorridorBoost(month: Int): Double {
        val isAutumn = month in 7..11
        val points = if (isAutumn) AiConfig.REFERENCE_POINTS.take(6) else AiConfig.REFERENCE_POINTS.takeLast(6)
        
        // We vragen de laatste 24 uur aan voor een venster-analyse
        val corridorData = WeatherManager.fetchCorridorForecast(points)
        if (corridorData.isEmpty()) return 0.0

        val now = java.time.LocalDateTime.now()
        val formatter = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm")

        var totalMaxScore = 0.0
        corridorData.forEach { (name, hourly) ->
            // Zoek de meest gunstige condities in de afgelopen 72 uur (3 dagen) voor dit punt
            val recentHours = hourly.filter { 
                try {
                    val dt = java.time.LocalDateTime.parse(it.time, formatter)
                    dt.isAfter(now.minusHours(72)) && dt.isBefore(now.plusHours(1))
                } catch (_: Exception) { false }
            }
            
            val bestSnapshotScore = recentHours.maxOfOrNull { entry ->
                val cur = Current(temperature2m = entry.temp, windSpeed10m = entry.windSpeed, windDirection10m = entry.windDeg)
                calculateSinglePointScore(cur, isAutumn)
            } ?: 0.0
            totalMaxScore += bestSnapshotScore
        }
        
        return totalMaxScore / points.size
    }

    /**
     * NIEUW: Haalt de corridor boost op uit de lokale database voor een historisch moment.
     */
    suspend fun getHistoricalCorridorBoost(context: Context, dayEpoch: Long, month: Int): Double = withContext(Dispatchers.IO) {
        val isAutumn = month in 7..11
        val points = if (isAutumn) AiConfig.REFERENCE_POINTS.take(6) else AiConfig.REFERENCE_POINTS.takeLast(6)
        val db = VoiceTallyDatabase.getDatabase(context)
        val dao = db.tellingDao()

        var totalMaxScore = 0.0
        val windowStart = dayEpoch - (72 * 3600)
        
        points.forEach { point ->
            var bestPointScore = 0.0
            // Check elk uur in het 72-uurs venster in het archief
            for (hour in 0 until 72) {
                val checkEpoch = windowStart + (hour * 3600)
                val w = dao.getWeather(point.name, checkEpoch)
                if (w != null) {
                    val cur = Current(temperature2m = w.temp, windSpeed10m = w.windSpeed10m, windDirection10m = w.windDir10m, pressureMsl = w.pressureMsl)
                    val score = calculateSinglePointScore(cur, isAutumn)
                    if (score > bestPointScore) bestPointScore = score
                }
            }
            totalMaxScore += bestPointScore
        }
        
        return@withContext totalMaxScore / points.size
    }

    fun calculateSinglePointScore(cur: Current, isAutumn: Boolean): Double {
        val w = WeatherManager.degTo16WindLabel(cur.windDirection10m)
        val p = cur.pressureMsl ?: 1013.0
        return if (isAutumn) {
            if (w in listOf("N","NNO","NO","ONO","O") && p > 1014.0) 1.0 else 0.0
        } else {
            if (w in listOf("Z","ZZW","ZW","WZW") && p > 1010.0) 1.0 else 0.0
        }
    }

    /**
     * Berekent de corridor-score op basis van een lijst met weer-snapshots.
     */
    fun calculateCorridorScore(statuses: List<Pair<String, Current>>, isAutumn: Boolean): Double {
        if (statuses.isEmpty()) return 0.0
        var matchCount = 0
        statuses.forEach { (_, cur) ->
            if (calculateSinglePointScore(cur, isAutumn) > 0.5) matchCount++
        }
        return (matchCount.toDouble() / statuses.size)
    }

    private fun getLocalSiteCluster(saf: SaFStorageHelper, lat: Double, lon: Double): List<String>? {
        return try {
            val jsonStr = saf.readTelpostMetadataJson() ?: return null
            val root = VT5App.json.decodeFromString<TelpostLocatiesRoot>(jsonStr)
            val ids = root.locaties.filter { calculateDistance(lat, lon, it.latitude, it.longitude) <= 35.0 }.map { it.telpostid }
            ids.ifEmpty { null }
        } catch (_: Exception) { null }
    }

    private fun parseWindLabelToDegrees(l: String?): Double? {
        val labels = arrayOf("N","NNO","NO","ONO","O","OZO","ZO","ZZO","Z","ZZW","ZW","WZW","W","WNW","NW","NNW")
        val i = labels.indexOf(l?.uppercase()); return if (i >= 0) i * 22.5 else null
    }

    private fun calculateDistance(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val r = 6371.0
        val dLat = Math.toRadians(lat2 - lat1); val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat/2).pow(2) + cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2).pow(2)
        return r * 2 * atan2(sqrt(a), sqrt(1 - a))
    }

    private data class ScoredSpecies(
        val soortid: String, 
        val soortnaam: String, 
        val score: Double, 
        val guild: SpeciesGuildMapper.Guild,
        val expectedIndex: Float? = null,
        val isPioneer: Boolean = false,
        val pioneerLabel: String? = null
    )
}
