package com.yvesds.vt5.ai

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.yvesds.vt5.R
import com.yvesds.vt5.core.database.VoiceTallyDatabase
import com.yvesds.vt5.core.database.dao.DayCountRowClean
import com.yvesds.vt5.core.opslag.SaFStorageHelper
import com.yvesds.vt5.features.serverdata.model.ServerDataCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.*
import android.os.Build
import kotlin.math.*

/**
 * [STABLE_AI_PROGNOSIS_ACTIVITY_V1 - 24 AUG 2026]
 * Nieuwe Activity voor de Live Migratie Prognose.
 * Gebruikt de bewezen seriële render-engine van de dagrapporten.
 */
class AiPrognoseActiviteit : AppCompatActivity() {

    private lateinit var database: VoiceTallyDatabase
    private lateinit var container: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.scherm_ai_prognose)

        database = VoiceTallyDatabase.getDatabase(this)
        container = findViewById(R.id.prognoseContainer)

        val data = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra("prognose_data", AiSuggestieData::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra<AiSuggestieData>("prognose_data")
        }
        if (data == null) {
            finish(); return
        }

        findViewById<TextView>(R.id.tvCondities).text = getString(R.string.bsi_conditions_line, data.weerBeschrijving)
        findViewById<View>(R.id.btnTerug).setOnClickListener { finish() }

        // Bind Telpost Info & Change Button
        lifecycleScope.launch {
            val loc = com.yvesds.vt5.utils.weather.WeatherManager.getLastKnownLocation(this@AiPrognoseActiviteit)
            val userLat = loc?.latitude ?: 51.2
            val userLon = loc?.longitude ?: 3.0

            val snapshot = withContext(Dispatchers.IO) { try { ServerDataCache.getOrLoad(this@AiPrognoseActiviteit) } catch (_: Exception) { null } }

            val saf = SaFStorageHelper(this@AiPrognoseActiviteit)
            val jsonStr = withContext(Dispatchers.IO) { saf.readTelpostMetadataJson() ?: "{}" }
            val root = try { com.yvesds.vt5.VT5App.json.decodeFromString<com.yvesds.vt5.core.database.entities.TelpostLocatiesRoot>(jsonStr) } catch (_: Exception) { null }
            val siteList = root?.locaties ?: emptyList()
            val closestSite = siteList.minByOrNull { BsiClusterManager.calculateDistanceKm(userLat, userLon, it.latitude, it.longitude) }
            val closestDist = closestSite?.let { BsiClusterManager.calculateDistanceKm(userLat, userLon, it.latitude, it.longitude) }

            val rawSiteId = closestSite?.telpostid
            val activeName = if (rawSiteId != null) snapshot?.sitesById?.get(rawSiteId)?.telpostnaam ?: rawSiteId else getString(R.string.bsi_feedback_unknown)
            findViewById<TextView>(R.id.tvTelpostPrognoseInfo)?.text = getString(R.string.bsi_forecast_gps_nearest, activeName, String.format(Locale.US, "%.1f", closestDist ?: 0.0))
        }

        findViewById<com.google.android.material.button.MaterialButton>(R.id.btnChangeTelpostPrognose)?.setOnClickListener {
            // Open 3-daagse forecast scherm waar de telpost vrij gekozen kan worden
            startActivity(Intent(this, AiForecastScherm::class.java))
        }

        buildDashboard(data)
    }

    private fun buildDashboard(data: AiSuggestieData) {
        lifecycleScope.launch {
            // 1. BEPAAL CLUSTER (Cruciaal anker voor de grafieklijnen)
            val saf = SaFStorageHelper(this@AiPrognoseActiviteit)
            val clusterIds = withContext(Dispatchers.IO) {
                try {
                    val jsonStr = saf.readTelpostMetadataJson() ?: "{}"
                    val root = com.yvesds.vt5.VT5App.json.decodeFromString<com.yvesds.vt5.core.database.entities.TelpostLocatiesRoot>(jsonStr)
                    val primarySite = root.locaties.firstOrNull()
                    if (primarySite != null) {
                        root.locaties.filter { 
                            val r = 6371.0
                            val dLat = Math.toRadians(it.latitude - primarySite.latitude)
                            val dLon = Math.toRadians(it.longitude - primarySite.longitude)
                            val a = sin(dLat/2).pow(2) + cos(Math.toRadians(primarySite.latitude)) * cos(Math.toRadians(it.latitude)) * sin(dLon/2).pow(2)
                            r * 2 * atan2(sqrt(a), sqrt(1 - a)) <= 35.0 
                        }.map { it.telpostid }
                    } else emptyList()
                } catch(_: Exception) { emptyList() }
            }

            // 2. VOEG HIGHLIGHTS TOE (Serieel) + bouw gecombineerde lijst voor live weergave
            val boiIds = data.rareHighlights.map { it.soortid }.distinct()

            // Determine whether passerines should be included (only if at least one passerine is >= threshold)
            val passersAllowed = data.guildResults.any { it.guildName.contains("Zang") && it.kans >= AiConfig.PASSERINES_MIN_PERCENT_TO_INCLUDE }

            // Build candidate map from guildResults
            val candidateMap = data.guildResults.associateBy { it.soortid }

            // Start final list with BOIs (always included, limited by AiConfig.BOI_TOP_N)
            val finalList = mutableListOf<VogelSuggestie>()
            for (bh in data.rareHighlights.sortedByDescending { it.kans }.take(AiConfig.BOI_TOP_N)) {
                finalList.add(bh)
            }

            // Then add remaining guildResults sorted by kans, skipping duplicates and optionally passerines
            for (it in data.guildResults.sortedByDescending { it.kans }) {
                if (finalList.size >= AiConfig.MAX_SPECIES_PER_DAY) break
                if (boiIds.contains(it.soortid)) continue
                val isPasserine = it.guildName.contains("Zang")
                if (isPasserine && !passersAllowed) continue
                finalList.add(it)
            }

            // Render BOI section (if any)
            if (data.rareHighlights.isNotEmpty()) {
                addSectionHeader("UITKIJKEN VOOR (KRENTEN):", getColor(R.color.vt5_orange))
                data.rareHighlights.sortedByDescending { it.kans }.take(AiConfig.BOI_TOP_N).forEach { item ->
                    val view = createSpeciesCard(item, isHighlight = true, clusterIds = clusterIds)
                    container.addView(view)
                }
                addDivider()
            }

            // 3. VOEG ALGEMENE PROGNOSE TOE (Serieel) - gereduceerd / gefilterd volgens AiConfig
            if (finalList.isNotEmpty()) {
                addSectionHeader("ALGEMENE PROGNOSE:", Color.WHITE)
                finalList.forEach { item ->
                    val view = createSpeciesCard(item, isHighlight = false, clusterIds = clusterIds)
                    container.addView(view)
                }
            }
        }
    }

    private fun addSectionHeader(title: String, color: Int) {
        val tv = TextView(this)
        tv.text = title; tv.setTextColor(color); tv.textSize = 14f; tv.setPadding(24, 32, 24, 16); tv.typeface = Typeface.DEFAULT_BOLD
        container.addView(tv)
    }

    private fun addDivider() {
        val d = View(this)
        d.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 2).apply { setMargins(0, 32, 0, 16) }
        d.setBackgroundColor(Color.parseColor("#444444"))
        container.addView(d)
    }

    private suspend fun createSpeciesCard(item: VogelSuggestie, isHighlight: Boolean, clusterIds: List<String>): View {
        val view = LayoutInflater.from(this).inflate(R.layout.item_ai_suggestion, container, false)
        
        val tvName = view.findViewById<TextView>(R.id.tvSpeciesName)
        val tvExpected = view.findViewById<TextView>(R.id.tvExpectedIndex)
        val tvScientific = view.findViewById<TextView>(R.id.tvScientificInfo)
        val tvHistoric = view.findViewById<TextView>(R.id.tvHistoric)
        val ivIcon = view.findViewById<ImageView>(R.id.ivSpecies)
        val chartView = view.findViewById<com.patrykandpatrick.vico.views.cartesian.CartesianChartView>(R.id.sparklinePhenology)
        val viewIndicator = view.findViewById<View>(R.id.viewDateIndicator)
        val clGraph = view.findViewById<View>(R.id.clGraphContainer)
        
        if (item.isPioneer && !item.pioneerLabel.isNullOrBlank()) {
            view.findViewById<TextView>(R.id.tvGuild).text = getString(R.string.bsi_guild_pioneer_format, item.guildName, item.pioneerLabel)
            val pioneerColor = if (item.pioneerLabel.contains("Late")) Color.parseColor("#80D8FF") else Color.parseColor("#A7FFEB")
            view.findViewById<com.google.android.material.card.MaterialCardView>(R.id.cardSuggestion)?.strokeColor = pioneerColor
            view.findViewById<com.google.android.material.card.MaterialCardView>(R.id.cardSuggestion)?.strokeWidth = 3
        } else {
            view.findViewById<TextView>(R.id.tvGuild).text = item.guildName
        }
        tvName.text = item.soortnaam
        tvName.setTextColor(if (isHighlight) getColor(R.color.vt5_orange) else getGuildColor(item.guildName))
        
        val norm = item.expectedIndex ?: 0f
        val normFmt = if (norm in 0.00001f..0.00999f) String.format(Locale.US, "%.4f", norm) else String.format(Locale.US, "%.2f", norm)
        tvExpected.text = getString(R.string.bsi_bph_label, normFmt)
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
            
            // Indicator
            val weekOfYear = Calendar.getInstance().get(Calendar.WEEK_OF_YEAR)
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
        
        return view
    }

    private fun calculatePeak(dayCounts: List<DayCountRowClean>): String {
        if (dayCounts.isEmpty()) return getString(R.string.bsi_peak_unknown)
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
            guildName.contains("Zeevogels") -> Color.MAGENTA
            guildName.contains("Stelt") -> Color.parseColor("#FF9800")
            guildName.contains("Water") -> Color.parseColor("#4FC3F7")
            guildName.contains("Kust") -> Color.parseColor("#009688")
            else -> Color.LTGRAY
        }
    }
}
