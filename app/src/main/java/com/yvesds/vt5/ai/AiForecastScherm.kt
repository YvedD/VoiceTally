package com.yvesds.vt5.ai

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.card.MaterialCardView
import com.yvesds.vt5.R
import com.yvesds.vt5.features.serverdata.model.ServerDataCache
import com.yvesds.vt5.core.database.VoiceTallyDatabase
import com.yvesds.vt5.core.database.dao.DayCountRowClean
import com.yvesds.vt5.core.opslag.SaFStorageHelper
import com.yvesds.vt5.core.ui.ProgressDialogHelper
import com.yvesds.vt5.utils.weather.WeatherManager
import com.yvesds.vt5.utils.weather.Current
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.*
import kotlin.math.*

/**
 * [STABLE_AI_FORECAST_V2 - 24 AUG 2026]
 * Scherm voor het tonen van de 3-daagse AI-prognose.
 * Gebruikt de wetenschappelijke standaard (BSI Kans, Norm, Pieken & Sparklines).
 */
class AiForecastScherm : AppCompatActivity() {

    private lateinit var database: VoiceTallyDatabase
    private val weeklyDistCache = mutableMapOf<String, List<com.yvesds.vt5.core.database.dao.WeekCountRow>>()
    private val dailyDistCache = mutableMapOf<String, List<DayCountRowClean>>()

    private var selectedLat: Double? = null
    private var selectedLon: Double? = null
    private var selectedSiteId: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.scherm_ai_forecast)

        lifecycleScope.launch {
            if (!com.yvesds.vt5.core.opslag.AppDataStore.isAiEnabled(this@AiForecastScherm)) {
                android.widget.Toast.makeText(this@AiForecastScherm, getString(R.string.bsi_disabled_toast), android.widget.Toast.LENGTH_SHORT).show()
                finish()
            }
        }

        database = VoiceTallyDatabase.getDatabase(this)

        findViewById<com.google.android.material.button.MaterialButton>(R.id.btnClose).setOnClickListener {
            finish()
        }

        findViewById<com.google.android.material.button.MaterialButton>(R.id.btnChangeTelpost)?.setOnClickListener {
            showTelpostSelectionDialog()
        }

        findViewById<com.google.android.material.button.MaterialButton>(R.id.btnStartForecastCalculation)?.setOnClickListener {
            loadForecast()
        }

        initSuggestedTelpostUI()
    }

    private fun initSuggestedTelpostUI() {
        lifecycleScope.launch {
            val loc = WeatherManager.getLastKnownLocation(this@AiForecastScherm)
            val userLat = loc?.latitude ?: 51.2
            val userLon = loc?.longitude ?: 3.0

            val snapshot = withContext(Dispatchers.IO) { try { ServerDataCache.getOrLoad(this@AiForecastScherm) } catch (_: Exception) { null } }
            val dbTelpostIds = withContext(Dispatchers.IO) { database.tellingDao().getUniqueTelpostIds() }

            val saf = SaFStorageHelper(this@AiForecastScherm)
            val jsonStr = withContext(Dispatchers.IO) { saf.readTelpostMetadataJson() ?: "{}" }
            val root = try { com.yvesds.vt5.VT5App.json.decodeFromString<com.yvesds.vt5.core.database.entities.TelpostLocatiesRoot>(jsonStr) } catch (_: Exception) { null }
            val allUserSites = root?.locaties ?: emptyList()

            // Alleen telposten gebruiken die DAADWERKELIJK data in de Room DB hebben!
            val activeDbSites = allUserSites.filter { dbTelpostIds.contains(it.telpostid) }

            val closestDbSite = activeDbSites.minByOrNull { BsiClusterManager.calculateDistanceKm(userLat, userLon, it.latitude, it.longitude) }
                ?: allUserSites.minByOrNull { BsiClusterManager.calculateDistanceKm(userLat, userLon, it.latitude, it.longitude) }
            val closestDist = closestDbSite?.let { BsiClusterManager.calculateDistanceKm(userLat, userLon, it.latitude, it.longitude) }

            val rawSiteId = selectedSiteId ?: closestDbSite?.telpostid
            val activeSiteName = if (rawSiteId != null) {
                snapshot?.sitesById?.get(rawSiteId)?.telpostnaam ?: rawSiteId
            } else getString(R.string.bsi_forecast_gps_position)

            val tvTelpostInfo = findViewById<TextView>(R.id.tvSelectedTelpostInfo)
            val infoText = if (selectedSiteId == null) {
                getString(R.string.bsi_forecast_gps_nearest, activeSiteName, String.format(Locale.US, "%.1f", closestDist ?: 0.0))
            } else {
                getString(R.string.bsi_forecast_site_selected, activeSiteName)
            }
            tvTelpostInfo?.text = infoText

            val container = findViewById<ViewGroup>(R.id.forecastContainer)
            container?.removeAllViews()

            val promptCard = LayoutInflater.from(this@AiForecastScherm).inflate(R.layout.item_ai_suggestion, container, false)
            promptCard.findViewById<TextView>(R.id.tvSpeciesName)?.text = getString(R.string.bsi_forecast_ready_title)
            promptCard.findViewById<TextView>(R.id.tvGuild)?.text = getString(R.string.bsi_forecast_ready_subtitle)
            promptCard.findViewById<TextView>(R.id.tvScientificInfo)?.text = getString(R.string.bsi_forecast_ready_instructions, infoText)
            promptCard.findViewById<View>(R.id.clGraphContainer)?.visibility = View.GONE
            promptCard.findViewById<View>(R.id.tvHistoric)?.visibility = View.GONE
            promptCard.findViewById<ImageView>(R.id.ivSpecies)?.setImageResource(R.drawable.ic_vt5_ai_horizon)
            container?.addView(promptCard)
        }
    }

    private fun showTelpostSelectionDialog() {
        lifecycleScope.launch {
            val snapshot = withContext(Dispatchers.IO) { try { ServerDataCache.getOrLoad(this@AiForecastScherm) } catch (_: Exception) { null } }
            val dbTelpostIds = withContext(Dispatchers.IO) { database.tellingDao().getUniqueTelpostIds() }

            if (dbTelpostIds.isEmpty()) {
                androidx.appcompat.app.AlertDialog.Builder(this@AiForecastScherm)
                    .setTitle(getString(R.string.bsi_forecast_no_data_title))
                    .setMessage(getString(R.string.bsi_forecast_no_data_msg))
                    .setPositiveButton(getString(R.string.dlg_ok), null)
                    .show()
                return@launch
            }

            val saf = SaFStorageHelper(this@AiForecastScherm)
            val jsonStr = withContext(Dispatchers.IO) { saf.readTelpostMetadataJson() ?: "{}" }
            val root = try { com.yvesds.vt5.VT5App.json.decodeFromString<com.yvesds.vt5.core.database.entities.TelpostLocatiesRoot>(jsonStr) } catch (_: Exception) { null }
            val userSites = root?.locaties?.filter { dbTelpostIds.contains(it.telpostid) } ?: emptyList()

            val displayList = mutableListOf<String>()
            displayList.add(getString(R.string.bsi_forecast_gps_auto_option))

            userSites.forEach {
                val siteName = snapshot?.sitesById?.get(it.telpostid)?.telpostnaam ?: it.telpostid
                displayList.add(getString(R.string.bsi_forecast_site_selected, siteName))
            }

            androidx.appcompat.app.AlertDialog.Builder(this@AiForecastScherm)
                .setTitle(getString(R.string.bsi_forecast_select_site_title))
                .setItems(displayList.toTypedArray()) { _, index ->
                    if (index == 0) {
                        selectedLat = null; selectedLon = null; selectedSiteId = null
                    } else {
                        val site = userSites[index - 1]
                        selectedLat = site.latitude; selectedLon = site.longitude; selectedSiteId = site.telpostid
                    }
                    initSuggestedTelpostUI()
                }
                .setNegativeButton(getString(R.string.dlg_cancel), null)
                .show()
        }
    }

    private fun loadForecast() {
        weeklyDistCache.clear()
        dailyDistCache.clear()
        lifecycleScope.launch {
            val progress = ProgressDialogHelper.show(this@AiForecastScherm, getString(R.string.bsi_forecast_calculating_progress))
            
            try {
                val loc = WeatherManager.getLastKnownLocation(this@AiForecastScherm)
                val userLat = loc?.latitude ?: 51.2
                val userLon = loc?.longitude ?: 3.0

                val snapshot = withContext(Dispatchers.IO) { try { ServerDataCache.getOrLoad(this@AiForecastScherm) } catch (_: Exception) { null } }
                val dbTelpostIds = withContext(Dispatchers.IO) { database.tellingDao().getUniqueTelpostIds() }

                val saf = SaFStorageHelper(this@AiForecastScherm)
                val jsonStr = withContext(Dispatchers.IO) { saf.readTelpostMetadataJson() ?: "{}" }
                val root = try { com.yvesds.vt5.VT5App.json.decodeFromString<com.yvesds.vt5.core.database.entities.TelpostLocatiesRoot>(jsonStr) } catch (_: Exception) { null }
                val allUserSites = root?.locaties ?: emptyList()
                val activeDbSites = allUserSites.filter { dbTelpostIds.contains(it.telpostid) }

                val closestDbSite = activeDbSites.minByOrNull { BsiClusterManager.calculateDistanceKm(userLat, userLon, it.latitude, it.longitude) }
                    ?: allUserSites.minByOrNull { BsiClusterManager.calculateDistanceKm(userLat, userLon, it.latitude, it.longitude) }
                val closestDbDist = closestDbSite?.let { BsiClusterManager.calculateDistanceKm(userLat, userLon, it.latitude, it.longitude) }

                val targetLat = selectedLat ?: closestDbSite?.latitude ?: userLat
                val targetLon = selectedLon ?: closestDbSite?.longitude ?: userLon
                val rawSiteId = selectedSiteId ?: closestDbSite?.telpostid
                val activeSiteName = if (rawSiteId != null) {
                    snapshot?.sitesById?.get(rawSiteId)?.telpostnaam ?: rawSiteId
                } else "GPS Positie"
                
                val tvTelpostInfo = findViewById<TextView>(R.id.tvSelectedTelpostInfo)
                val infoText = if (selectedSiteId == null) {
                    "📍 $activeSiteName (GPS Dichtstbijzijnde ${String.format(Locale.US, "%.1f", closestDbDist ?: 0.0)} km)"
                } else {
                    "📌 Telpost: $activeSiteName"
                }
                tvTelpostInfo?.text = infoText

                // 1. HAAL WEERSVERWACHTING OP
                val hourlyData = WeatherManager.fetch72HourForecast(targetLat, targetLon)
                if (hourlyData == null || hourlyData.isEmpty()) {
                    showError("Kon weersverwachting niet ophalen"); progress.dismiss(); return@launch
                }

                // BEPAAL CLUSTER VIA BSICLUSTERMANAGER
                val clusterIds = BsiClusterManager.getClusterSiteIds(this@AiForecastScherm, targetLat, targetLon)

                val container = findViewById<ViewGroup>(R.id.forecastContainer)
                container.removeAllViews()

                val sdf = SimpleDateFormat("EEEE d MMMM", Locale("nl", "BE"))
                val dailySnapshots = hourlyData.filter { it.time.endsWith("T10:00") }

                // 2. CORRIDOR VOORSPELLING OPHALEN
                val calNow = Calendar.getInstance()
                val isAutumn = (calNow.get(Calendar.MONTH) + 1) in 7..11
                val points = if (isAutumn) AiConfig.REFERENCE_POINTS.take(6) else AiConfig.REFERENCE_POINTS.takeLast(6)
                val corridorForecast = withContext(Dispatchers.IO) { WeatherManager.fetchCorridorForecast(points) }

                for (snapshot in dailySnapshots) {
                    val dayView = LayoutInflater.from(this@AiForecastScherm).inflate(R.layout.item_ai_forecast_day, container, false)
                    
                    // TABLET OPTIMALISATIE: Breedte verdelen in het raster
                    if (container is android.widget.GridLayout) {
                        val gridParams = android.widget.GridLayout.LayoutParams()
                        gridParams.width = 0
                        gridParams.columnSpec = android.widget.GridLayout.spec(android.widget.GridLayout.UNDEFINED, 1f)
                        gridParams.setMargins(8, 8, 8, 8)
                        dayView.layoutParams = gridParams
                    }
                    
                    val dateParts = snapshot.time.split("T")[0].split("-")
                    val snapshotCal = Calendar.getInstance().apply {
                        set(dateParts[0].toInt(), dateParts[1].toInt() - 1, dateParts[2].toInt())
                    }
                    
                    dayView.findViewById<TextView>(R.id.tvDayTitle).text = sdf.format(snapshotCal.time).replaceFirstChar { it.uppercase() }
                    val bft = WeatherManager.msToBeaufort(snapshot.windSpeed)
                    val windLabel = WeatherManager.degTo16WindLabel(snapshot.windDeg)
                    val temp = snapshot.temp?.roundToInt() ?: "?"
                    dayView.findViewById<TextView>(R.id.tvWeatherSummary).text = getString(R.string.bsi_forecast_weather_summary, windLabel, bft, temp.toString())
                    
                    // Bepaal corridor boost voor deze specifieke toekomstige dag
                    val regBoost = calculateCorridorBoostAtTime(snapshot.time, corridorForecast, isAutumn)

                    // Voer AI Inference uit voor deze dag (Twee modi: Baseline zonder Neural, En met Neural)
                    val pseudoCurrent = Current(temperature2m = snapshot.temp, windSpeed10m = snapshot.windSpeed, windDirection10m = snapshot.windDeg)
                    val aiBaseline = AiInferenceEngine.getSuggesties(this@AiForecastScherm, pseudoCurrent, 10, providedRegBoost = regBoost, useNeural = false)
                    val aiWithNeural = AiInferenceEngine.getSuggesties(this@AiForecastScherm, pseudoCurrent, 10, providedRegBoost = regBoost, useNeural = true)

                    val baselineMap = aiBaseline.guildResults.associateBy { it.soortid }
                    val withMap = aiWithNeural.guildResults.associateBy { it.soortid }
                    val allIds = (baselineMap.keys + withMap.keys).toList()

                    val speciesGrid = dayView.findViewById<GridLayout>(R.id.speciesGrid)
                    val isTablet = resources.configuration.smallestScreenWidthDp >= 600
                    if (speciesGrid != null) {
                        speciesGrid.columnCount = if (isTablet) 2 else 1

                        // Combineer en sorteer op de hoogste van beide kansen.
                        // Prioriteiten en limieten zijn centraal configureerbaar via AiConfig:
                        // - Top BOI (krenten) eerst (AiConfig.BOI_TOP_N)
                        // - Maximaal AiConfig.MAX_SPECIES_PER_DAY per dag
                        val maxPerDay = AiConfig.MAX_SPECIES_PER_DAY

                        val candidates = allIds.map { id ->
                            val b = baselineMap[id]
                            val w = withMap[id]
                            val maxProb = max(b?.kans ?: 0, w?.kans ?: 0)
                            Triple(id, maxProb, Pair(b, w))
                        }.filter { it.second > 0 }

                        // BOI (krenten) ids from both models
                        val boiIds = (aiBaseline.rareHighlights.map { it.soortid } + aiWithNeural.rareHighlights.map { it.soortid }).distinct()

                        // Map for quick lookup
                        val candidateById = candidates.associateBy { it.first }

                        // Build BOI triples (fall back to rareHighlights values if absent in candidateById)
                        val boiTriples = boiIds.mapNotNull { id ->
                            candidateById[id] ?: run {
                                // try to recover probability from the rareHighlights lists
                                val r = aiBaseline.rareHighlights.find { it.soortid == id } ?: aiWithNeural.rareHighlights.find { it.soortid == id }
                                if (r != null) Triple(id, r.kans, Pair(null, null)) else null
                            }
                        }.sortedByDescending { it.second }

                        // Determine whether passerines should be included (only if at least one passerine is >= threshold)
                        val passersAllowed = candidates.any { triple ->
                            val guildName = triple.third.first?.guildName ?: triple.third.second?.guildName ?: ""
                            guildName.contains("Zang") && triple.second >= AiConfig.PASSERINES_MIN_PERCENT_TO_INCLUDE
                        }

                        val finalList = mutableListOf<Triple<String, Int, Pair<VogelSuggestie?, VogelSuggestie?>>>()

                        // Add BOIs first (always included)
                        for (t in boiTriples) {
                            if (finalList.size >= maxPerDay) break
                            finalList.add(t)
                        }

                        // Add remaining candidates sorted by probability, skipping duplicates and optionally passerines
                        val remaining = candidates.sortedByDescending { it.second }
                        for (t in remaining) {
                            if (finalList.size >= maxPerDay) break
                            if (boiIds.contains(t.first)) continue // already added

                            val guildName = t.third.first?.guildName ?: t.third.second?.guildName ?: ""
                            val isPasserine = guildName.contains("Zang")
                            if (isPasserine && !passersAllowed) continue

                            finalList.add(t)
                        }

                        // Render final list
                        for ((id, _, pair) in finalList) {
                            val b = pair.first
                            val w = pair.second
                            val specView = createComparativeSpeciesCard(b, w, snapshotCal, clusterIds)

                            if (isTablet) {
                                val gridParams = GridLayout.LayoutParams()
                                gridParams.width = 0
                                gridParams.columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                                specView.layoutParams = gridParams
                            }

                            speciesGrid.addView(specView)
                        }
                    }
                    
                    container.addView(dayView)
                }

            } catch (e: Exception) {
                showError("Fout bij berekenen prognose: ${e.message}")
            } finally {
                progress.dismiss()
            }
        }
    }

    private suspend fun createSpeciesCard(item: VogelSuggestie, targetDate: Calendar, clusterIds: List<String>): View {
        val view = LayoutInflater.from(this).inflate(R.layout.item_forecast_species, null)
        
        val tvName = view.findViewById<TextView>(R.id.tvSpeciesName)
        val tvScientific = view.findViewById<TextView>(R.id.tvScientificInfo)
        val tvHistoric = view.findViewById<TextView>(R.id.tvHistoric)
        val ivIcon = view.findViewById<ImageView>(R.id.ivSpecies)
        val chartView = view.findViewById<com.patrykandpatrick.vico.views.cartesian.CartesianChartView>(R.id.sparklinePhenology)
        val viewIndicator = view.findViewById<View>(R.id.viewDateIndicator)
        val clGraph = view.findViewById<View>(R.id.clGraphContainer)
        
        view.findViewById<TextView>(R.id.tvGuild).text = item.guildName
        tvName.text = item.soortnaam
        
        // BSI Kans & Norm (Met 4 decimalen voor zeldzame soorten / Krenten)
        val norm = item.expectedIndex ?: 0f
        val normFmt = if (norm in 0.00001f..0.00999f) String.format(Locale.US, "%.4f", norm) else String.format(Locale.US, "%.2f", norm)
        view.findViewById<TextView>(R.id.tvProbability).text = getString(R.string.bsi_forecast_prob_pct, item.kans)
        tvScientific.text = getString(R.string.bsi_scientific_chance_norm, item.kans, normFmt)
        
        // Foto
        if (!item.latinName.isNullOrBlank()) {
            val bitmap = withContext(Dispatchers.IO) { SpeciesImageHelper.getThumbnail(item.latinName) }
            if (bitmap != null) ivIcon.setImageBitmap(bitmap)
        }

        // Data & Grafiek (52-weken distributie)
        val distWeeks = withContext(Dispatchers.IO) { database.tellingDao().getSpeciesWeeklyDistribution(item.soortid, clusterIds) }
        val distDays = withContext(Dispatchers.IO) { database.tellingDao().getSpeciesDailyDistribution(item.soortid, clusterIds) }

        if (distWeeks.isNotEmpty()) {
            clGraph.visibility = View.VISIBLE
            PhenologySparklineHelper.setupWeekly(chartView, distWeeks)
            
            // Indicator op de voorspelde week
            val weekOfYear = targetDate.get(Calendar.WEEK_OF_YEAR)
            chartView.post {
                viewIndicator.x = chartView.left + (chartView.width * (weekOfYear / 53f))
                viewIndicator.visibility = View.VISIBLE; viewIndicator.bringToFront()
            }

            // Pieken
            val spring = calculatePeak(distDays.filter { it.day <= 166 })
            val autumn = calculatePeak(distDays.filter { it.day > 166 })
            tvHistoric.text = getString(R.string.bsi_historic_peaks, spring, autumn)
            tvHistoric.visibility = View.VISIBLE
        } else {
            clGraph.visibility = View.GONE; tvHistoric.visibility = View.GONE
        }
        
        if (item.isPioneer && !item.pioneerLabel.isNullOrBlank()) {
            view.findViewById<TextView>(R.id.tvGuild).text = getString(R.string.bsi_guild_pioneer_format, item.guildName, item.pioneerLabel)
            val pioneerColor = if (item.pioneerLabel.contains("Late")) Color.parseColor("#80D8FF") else Color.parseColor("#A7FFEB")
            view.findViewById<MaterialCardView>(R.id.cardSpecies)?.strokeColor = pioneerColor
            view.findViewById<MaterialCardView>(R.id.cardSpecies)?.strokeWidth = 3
        } else {
            view.findViewById<TextView>(R.id.tvGuild).text = item.guildName
            view.findViewById<MaterialCardView>(R.id.cardSpecies)?.strokeColor = getGuildColor(item.guildName)
        }
        return view
    }

    /**
     * Creëert een vergelijkende kaart die laat zien welke kansen elk model gaf.
     */
    private suspend fun createComparativeSpeciesCard(
        baseline: VogelSuggestie?,
        experimental: VogelSuggestie?,
        targetDate: Calendar,
        clusterIds: List<String>
    ): View {
        val primary = experimental ?: baseline ?: return createSpeciesCard(baseline ?: experimental!!, targetDate, clusterIds)
        val view = LayoutInflater.from(this).inflate(R.layout.item_forecast_species, null)

        val tvName = view.findViewById<TextView>(R.id.tvSpeciesName)
        val tvScientific = view.findViewById<TextView>(R.id.tvScientificInfo)
        val tvHistoric = view.findViewById<TextView>(R.id.tvHistoric)
        val tvSources = view.findViewById<TextView>(R.id.tvModelSources)
        val ivIcon = view.findViewById<ImageView>(R.id.ivSpecies)
        val chartView = view.findViewById<com.patrykandpatrick.vico.views.cartesian.CartesianChartView>(R.id.sparklinePhenology)
        val viewIndicator = view.findViewById<View>(R.id.viewDateIndicator)
        val clGraph = view.findViewById<View>(R.id.clGraphContainer)

        view.findViewById<TextView>(R.id.tvGuild).text = primary.guildName
        tvName.text = primary.soortnaam

        val norm = primary.expectedIndex ?: 0f
        val normFmt = if (norm in 0.00001f..0.00999f) String.format(Locale.US, "%.4f", norm) else String.format(Locale.US, "%.2f", norm)
        // Compose probability display
        val bProb = baseline?.kans ?: 0
        val eProb = experimental?.kans ?: 0
        view.findViewById<TextView>(R.id.tvProbability).text = getString(R.string.bsi_forecast_prob_compare, bProb, eProb)
        tvScientific.text = getString(R.string.bsi_scientific_chance_norm, max(bProb, eProb), normFmt)

        // Sources line (clear labels)
        val sources = mutableListOf<String>()
        if (baseline != null) sources.add(getString(R.string.bsi_source_heuristic))
        if (experimental != null) sources.add(getString(R.string.bsi_source_prototype))
        tvSources.text = getString(R.string.bsi_sources_format, sources.joinToString(" / "))

        // Foto
        if (!primary.latinName.isNullOrBlank()) {
            val bitmap = withContext(Dispatchers.IO) { SpeciesImageHelper.getThumbnail(primary.latinName) }
            if (bitmap != null) ivIcon.setImageBitmap(bitmap)
        }

        // Data & Grafiek (52-weken distributie)
        val distWeeks = withContext(Dispatchers.IO) { database.tellingDao().getSpeciesWeeklyDistribution(primary.soortid, clusterIds) }
        val distDays = withContext(Dispatchers.IO) { database.tellingDao().getSpeciesDailyDistribution(primary.soortid, clusterIds) }

        if (distWeeks.isNotEmpty()) {
            clGraph.visibility = View.VISIBLE
            PhenologySparklineHelper.setupWeekly(chartView, distWeeks)

            // Indicator op de voorspelde week
            val weekOfYear = targetDate.get(Calendar.WEEK_OF_YEAR)
            chartView.post {
                viewIndicator.x = chartView.left + (chartView.width * (weekOfYear / 53f))
                viewIndicator.visibility = View.VISIBLE; viewIndicator.bringToFront()
            }

            // Pieken
            val spring = calculatePeak(distDays.filter { it.day <= 166 })
            val autumn = calculatePeak(distDays.filter { it.day > 166 })
            tvHistoric.text = getString(R.string.bsi_historic_peaks, spring, autumn)
            tvHistoric.visibility = View.VISIBLE
        } else {
            clGraph.visibility = View.GONE; tvHistoric.visibility = View.GONE
        }

        view.findViewById<MaterialCardView>(R.id.cardSpecies).strokeColor = getGuildColor(primary.guildName)
        return view
    }

    private fun calculatePeak(dayCounts: List<DayCountRowClean>): String {
        if (dayCounts.isEmpty()) return "onbekend"
        val maxRow = dayCounts.maxByOrNull { it.count } ?: return "onbekend"
        if (maxRow.count <= 0L) return "onbekend"
        val threshold = maxRow.count * 0.5
        val window = dayCounts.filter { it.count >= threshold }
        val sdf = SimpleDateFormat("d MMM", Locale("nl", "BE"))
        val calS = Calendar.getInstance().apply { set(Calendar.DAY_OF_YEAR, window.first().day) }
        val calE = Calendar.getInstance().apply { set(Calendar.DAY_OF_YEAR, window.last().day) }
        return if (window.first().day == window.last().day) sdf.format(calS.time) else "${sdf.format(calS.time)} - ${sdf.format(calE.time)}"
    }

    private fun getGuildColor(guildName: String): Int {
        return when {
            guildName.contains("Zang") -> Color.CYAN
            guildName.contains("Roof") -> Color.YELLOW
            guildName.contains("Reiger") -> Color.GREEN
            guildName.contains("Zee") -> Color.MAGENTA
            guildName.contains("Stelt") -> Color.parseColor("#FF9800")
            guildName.contains("Water") -> Color.parseColor("#4FC3F7")
            guildName.contains("Kust") -> Color.parseColor("#009688")
            else -> Color.parseColor("#333333")
        }
    }

    private fun calculateCorridorBoostAtTime(targetTime: String, forecast: Map<String, List<WeatherManager.HourlyForecast>>, isAutumn: Boolean): Double {
        val formatter = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm")
        val targetDt = java.time.LocalDateTime.parse(targetTime, formatter)
        
        var totalMaxScore = 0.0
        forecast.forEach { (_, hourly) ->
            val windowHours = hourly.filter { 
                try {
                    val dt = java.time.LocalDateTime.parse(it.time, formatter)
                    dt.isAfter(targetDt.minusHours(6)) && dt.isBefore(targetDt.plusHours(1))
                } catch (_: Exception) { false }
            }
            val bestInWindow = windowHours.maxOfOrNull { entry ->
                val cur = Current(temperature2m = entry.temp, windSpeed10m = entry.windSpeed, windDirection10m = entry.windDeg)
                AiInferenceEngine.calculateSinglePointScore(cur, isAutumn)
            } ?: 0.0
            totalMaxScore += bestInWindow
        }
        return if (forecast.isEmpty()) 0.0 else totalMaxScore / forecast.size
    }

    private fun showError(msg: String) {
        val container = findViewById<LinearLayout>(R.id.forecastContainer)
        val tv = TextView(this)
        tv.text = msg; tv.setTextColor(getColor(R.color.vt5_red))
        container.addView(tv)
    }
}
