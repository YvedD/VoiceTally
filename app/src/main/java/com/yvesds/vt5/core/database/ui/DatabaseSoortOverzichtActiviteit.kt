package com.yvesds.vt5.core.database.ui

import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.tabs.TabLayout
import com.patrykandpatrick.vico.core.cartesian.CartesianChart
import com.patrykandpatrick.vico.core.cartesian.axis.Axis
import com.patrykandpatrick.vico.core.cartesian.axis.VerticalAxis
import com.patrykandpatrick.vico.core.cartesian.data.CartesianChartModelProducer
import com.patrykandpatrick.vico.core.cartesian.data.lineSeries
import com.patrykandpatrick.vico.core.cartesian.layer.LineCartesianLayer
import com.patrykandpatrick.vico.core.common.Fill
import com.patrykandpatrick.vico.views.cartesian.CartesianChartView
import com.patrykandpatrick.vico.views.cartesian.ScrollHandler
import com.patrykandpatrick.vico.views.cartesian.ZoomHandler
import com.patrykandpatrick.vico.core.cartesian.Zoom
import com.yvesds.vt5.R
import com.yvesds.vt5.core.database.VoiceTallyDatabase
import com.yvesds.vt5.core.database.dao.SpeciesWindDatasetRow
import com.yvesds.vt5.core.database.dao.SpeciesWindStatsRow
import com.yvesds.vt5.core.database.dao.WaarnemingWithHeaderInfo
import com.yvesds.vt5.core.database.entities.TellingHeader
import com.yvesds.vt5.core.database.entities.Waarneming
import com.yvesds.vt5.core.opslag.FileLogger
import com.yvesds.vt5.core.ui.ChartExportHelper
import com.yvesds.vt5.features.serverdata.model.ServerDataCache
import kotlinx.coroutines.*
import java.time.Instant
import java.time.ZoneId
import java.util.*

/**
 * DatabaseSoortOverzichtActiviteit - Toont waarnemingen per soort met wind-grafieken.
 * Laag-volgorde: Wind (achter), Retour (midden), Trek (voor).
 */
class DatabaseSoortOverzichtActiviteit : AppCompatActivity() {

    private lateinit var database: VoiceTallyDatabase
    private lateinit var fileLogger: FileLogger
    private lateinit var recyclerView: RecyclerView
    private lateinit var tvSoortInfo: TextView
    private lateinit var layoutGrafieken: LinearLayout
    private lateinit var tabLayout: TabLayout
    private lateinit var gridWindCharts: GridLayout
    private lateinit var spinnerSiteFilter: Spinner
    private lateinit var spinnerYears: Spinner
    private lateinit var atvSoortZoeken: AutoCompleteTextView

    private var selectedSoortId: String? = null
    private var adapter = SimpleWaarnemingAdapter()
    private val chartBindings = linkedMapOf<String, WindChartBinding>()
    private val windDirections = listOf("N", "NNO", "NO", "ONO", "O", "OZO", "ZO", "ZZO", "Z", "ZZW", "ZW", "WZW", "W", "WNW", "NW", "NNW")

    private var availableSiteIds = mutableListOf<String?>()

    private var cardGlobalChart: View? = null
    private var tvGlobalChartHeader: TextView? = null
    private var cbGlobalShowTrek: com.google.android.material.checkbox.MaterialCheckBox? = null
    private var cbGlobalShowReturn: com.google.android.material.checkbox.MaterialCheckBox? = null
    private var chartGlobal: CartesianChartView? = null
    private val globalChartProducer = CartesianChartModelProducer()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.scherm_db_soort_overzicht)

        database = VoiceTallyDatabase.getDatabase(this)
        fileLogger = FileLogger(this)
        
        recyclerView = findViewById(R.id.rvWaarnemingen)
        tvSoortInfo = findViewById(R.id.tvSoortInfo)
        layoutGrafieken = findViewById(R.id.layoutGrafieken)
        tabLayout = findViewById(R.id.tabSoortOverzicht)
        gridWindCharts = findViewById(R.id.gridWindCharts)
        spinnerSiteFilter = findViewById(R.id.spinnerSiteFilter)
        spinnerYears = findViewById(R.id.spinnerYears)
        atvSoortZoeken = findViewById(R.id.atvSoortZoeken)

        recyclerView.layoutManager = LinearLayoutManager(this)
        recyclerView.adapter = adapter

        setupSiteFilter()
        setupSearch()
        setupYearSelector()
        setupGlobalChart()

        tabLayout.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab?) {
                if (tab?.position == 1) {
                    layoutGrafieken.visibility = View.VISIBLE
                    gridWindCharts.visibility = View.VISIBLE
                    recyclerView.visibility = View.GONE
                    prepareAndShowCharts()
                } else {
                    layoutGrafieken.visibility = View.GONE
                    gridWindCharts.visibility = View.GONE
                    recyclerView.visibility = View.VISIBLE
                    loadWaarnemingen()
                }
            }
            override fun onTabUnselected(tab: TabLayout.Tab?) {}
            override fun onTabReselected(tab: TabLayout.Tab?) {}
        })

        findViewById<View>(R.id.btnTerug).setOnClickListener { finish() }
    }

    private fun setupSiteFilter() {
        lifecycleScope.launch {
            val snapshot = withContext(Dispatchers.IO) { ServerDataCache.getOrLoad(this@DatabaseSoortOverzichtActiviteit) }
            val siteList = mutableListOf("Alle Telposten")
            availableSiteIds.clear()
            availableSiteIds.add(null)
            snapshot?.sitesById?.values?.sortedBy { it.telpostnaam }?.forEach {
                siteList.add("${it.telpostnaam} (${it.telpostid})")
                availableSiteIds.add(it.telpostid)
            }
            val spinnerAdapter = ArrayAdapter(this@DatabaseSoortOverzichtActiviteit, android.R.layout.simple_spinner_item, siteList)
            spinnerAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            spinnerSiteFilter.adapter = spinnerAdapter
            spinnerSiteFilter.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p0: AdapterView<*>?, p1: View?, pos: Int, p3: Long) { refreshCurrentTab() }
                override fun onNothingSelected(p0: AdapterView<*>?) {}
            }
        }
    }

    private fun setupSearch() {
        lifecycleScope.launch {
            val snapshot = withContext(Dispatchers.IO) { ServerDataCache.getOrLoad(this@DatabaseSoortOverzichtActiviteit) }
            val speciesList = snapshot?.speciesById?.values?.sortedBy { it.soortnaam } ?: emptyList()
            val names = speciesList.map { it.soortnaam }
            
            val searchAdapter = ArrayAdapter(this@DatabaseSoortOverzichtActiviteit, android.R.layout.simple_dropdown_item_1line, names)
            atvSoortZoeken.setAdapter(searchAdapter)
            atvSoortZoeken.setOnItemClickListener { parent, _, position, _ ->
                val selectedName = parent.getItemAtPosition(position) as String
                val species = speciesList.find { it.soortnaam == selectedName }
                if (species != null) {
                    selectedSoortId = species.soortid
                    tvSoortInfo.text = getString(R.string.db_soort_header_format, selectedName, species.soortid)
                    refreshCurrentTab()
                }
            }

            // Check if intent passed a species ID or auto pre-select the first species
            if (selectedSoortId == null) {
                val intentSpeciesId = intent.getStringExtra("SOORT_ID")
                    ?: intent.getStringExtra("soort_id")
                    ?: intent.getStringExtra("soortId")

                val initialSpecies = if (!intentSpeciesId.isNullOrBlank()) {
                    speciesList.find { it.soortid == intentSpeciesId }
                } else {
                    val dbSpeciesIds = withContext(Dispatchers.IO) { database.tellingDao().getAllUniqueSpeciesIds() }
                    val firstDbId = dbSpeciesIds.firstOrNull()
                    speciesList.find { it.soortid == firstDbId } ?: speciesList.firstOrNull()
                }

                if (initialSpecies != null) {
                    selectedSoortId = initialSpecies.soortid
                    atvSoortZoeken.setText(initialSpecies.soortnaam, false)
                    tvSoortInfo.text = getString(R.string.db_soort_header_format, initialSpecies.soortnaam, initialSpecies.soortid)
                    ensureWindChartsCreated()
                    refreshCurrentTab()
                }
            }
        }
    }

    private fun setupYearSelector() {
        lifecycleScope.launch {
            val years = withContext(Dispatchers.IO) { database.tellingDao().getAvailableYears() }
            val yearList = mutableListOf("Alle jaren")
            yearList.addAll(years.filterNotNull())
            val yearAdapter = ArrayAdapter(this@DatabaseSoortOverzichtActiviteit, android.R.layout.simple_spinner_item, yearList)
            yearAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            spinnerYears.adapter = yearAdapter
            spinnerYears.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p0: AdapterView<*>?, p1: View?, pos: Int, p3: Long) { refreshCurrentTab() }
                override fun onNothingSelected(p0: AdapterView<*>?) {}
            }
        }
    }

    private fun refreshCurrentTab() {
        if (tabLayout.selectedTabPosition == 1) prepareAndShowCharts()
        else loadWaarnemingen()
    }

    private fun loadWaarnemingen() {
        val soortId = selectedSoortId ?: return
        val year = if (spinnerYears.selectedItemPosition > 0) spinnerYears.selectedItem.toString() else null
        val siteIdx = spinnerSiteFilter.selectedItemPosition
        val siteId = if (siteIdx > 0) availableSiteIds[siteIdx] else null

        lifecycleScope.launch(Dispatchers.IO) {
            // Gebruik de nieuwe snelle query met JOIN.
            // Voor nu laden we de eerste 500 records (genoeg voor overzicht).
            // Paging kan later volledig geïmplementeerd worden indien nodig.
            val data = database.tellingDao().getWaarnemingenWithHeaderInfo(soortId, siteId, year, 500, 0)
            val name = SpeciesNameResolver.getName(this@DatabaseSoortOverzichtActiviteit, soortId)

            withContext(Dispatchers.Main) { 
                adapter.submitList(data, name) 
            }
        }
    }

    private fun setupGlobalChart() {
        cardGlobalChart = findViewById(R.id.cardGlobalChart)
        tvGlobalChartHeader = findViewById(R.id.tvGlobalChartHeader)
        cbGlobalShowTrek = findViewById(R.id.cbGlobalShowTrek)
        cbGlobalShowReturn = findViewById(R.id.cbGlobalShowReturn)
        chartGlobal = findViewById(R.id.chartGlobal)

        val chart = chartGlobal ?: return

        val colorAantal = VicoLineChartHelper.getColorTrek(this)
        val colorTerug = VicoLineChartHelper.getColorTerug(this)

        cbGlobalShowTrek?.buttonTintList = android.content.res.ColorStateList.valueOf(colorAantal)
        cbGlobalShowTrek?.setTextColor(colorAantal)

        cbGlobalShowReturn?.buttonTintList = android.content.res.ColorStateList.valueOf(colorTerug)
        cbGlobalShowReturn?.setTextColor(colorTerug)

        val listener = { _: View? -> prepareAndShowCharts() }
        cbGlobalShowTrek?.setOnClickListener(listener)
        cbGlobalShowReturn?.setOnClickListener(listener)

        val rgGlobalSeason = findViewById<RadioGroup>(R.id.rgGlobalSeason)
        rgGlobalSeason?.setOnCheckedChangeListener { _, checkedId ->
            val targetSubRbId = when (checkedId) {
                R.id.rbGlobalSpring -> R.id.rbSpring
                R.id.rbGlobalAutumn -> R.id.rbAutumn
                else -> R.id.rbYear
            }
            chartBindings.values.forEach { binding ->
                binding.rgSeason.check(targetSubRbId)
            }
            prepareAndShowCharts()
        }

        chart.modelProducer = globalChartProducer
        val bgColor = ContextCompat.getColor(this, R.color.grafiek_achtergrondkleur)
        chart.setBackgroundColor(bgColor)

        val thickness = VicoLineChartHelper.getLineThicknessDp(this)

        chart.zoomHandler = ZoomHandler(zoomEnabled = false, initialZoom = Zoom.Content)
        chart.scrollHandler = ScrollHandler(scrollEnabled = false)

        chart.chart = CartesianChart(
            layers = arrayOf(
                LineCartesianLayer(
                    lineProvider = LineCartesianLayer.LineProvider.series(
                        LineCartesianLayer.Line(
                            fill = LineCartesianLayer.LineFill.single(Fill(colorTerug)),
                            thicknessDp = thickness
                        ),
                        LineCartesianLayer.Line(
                            fill = LineCartesianLayer.LineFill.single(Fill(colorAantal)),
                            thicknessDp = thickness
                        )
                    ),
                    verticalAxisPosition = Axis.Position.Vertical.Start
                )
            ),
            startAxis = VerticalAxis.start(label = VicoLineChartHelper.whiteAxisLabel),
            bottomAxis = VicoLineChartHelper.createMonthLabelAxis()
        )

        val btnExportGlobal = findViewById<View>(R.id.btnExportGlobalChart)
        val performGlobalExport = {
            val card = cardGlobalChart
            if (card != null) {
                val speciesName = atvSoortZoeken.text?.toString()?.ifBlank { selectedSoortId ?: "Soort" } ?: "Soort"
                val siteName = spinnerSiteFilter.selectedItem?.toString()?.ifBlank { "AlleTelposten" } ?: "AlleTelposten"

                lifecycleScope.launch {
                    ChartExportHelper.exportCardToHighResPng(
                        context = this@DatabaseSoortOverzichtActiviteit,
                        cardView = card,
                        speciesName = speciesName,
                        siteName = siteName,
                        chartType = "GlobaleJaarTrend"
                    )
                }
            }
        }

        btnExportGlobal?.setOnClickListener { performGlobalExport() }
        cardGlobalChart?.setOnLongClickListener {
            performGlobalExport()
            true
        }

        ensureWindChartsCreated()
    }

    private fun isWindDirectionMatch(dbWind: String, chartDir: String): Boolean {
        val clean = dbWind.trim().uppercase()
        val target = chartDir.trim().uppercase()
        if (clean.isEmpty() || target.isEmpty()) return false
        if (clean == target) return true
        
        val equivalent = when (target) {
            "NNO" -> "NNE"
            "NO"  -> "NE"
            "ONO" -> "ENE"
            "O"   -> "E"
            "OZO" -> "ESE"
            "ZO"  -> "SE"
            "ZZO" -> "SSE"
            "Z"   -> "S"
            "ZZW" -> "SSW"
            "ZW"  -> "SW"
            "WZW" -> "WSW"
            else  -> ""
        }
        if (equivalent.isNotEmpty() && clean == equivalent) return true

        val reverseEquivalent = when (clean) {
            "NNO" -> "NNE"
            "NO"  -> "NE"
            "ONO" -> "ENE"
            "O"   -> "E"
            "OZO" -> "ESE"
            "ZO"  -> "SE"
            "ZZO" -> "SSE"
            "Z"   -> "S"
            "ZZW" -> "SSW"
            "ZW"  -> "SW"
            "WZW" -> "WSW"
            else  -> ""
        }
        if (reverseEquivalent.isNotEmpty() && reverseEquivalent == target) return true

        if (clean.endsWith("_$target") || (equivalent.isNotEmpty() && clean.endsWith("_$equivalent"))) return true

        return false
    }

    private fun prepareAndShowCharts() {
        val soortId = selectedSoortId
        val siteIdx = spinnerSiteFilter.selectedItemPosition
        val filterSiteId = if (siteIdx > 0) availableSiteIds[siteIdx] else null
        val filterYear = if (spinnerYears.selectedItemPosition > 0) spinnerYears.selectedItem.toString() else null

        lifecycleScope.launch(Dispatchers.IO) {
            // DE SUPER-QUERY: Alle data voor alle 16 grafieken in één keer geaggregeerd (of lege lijst bij geen soort).
            val stats = if (!soortId.isNullOrBlank()) {
                database.tellingDao().getSpeciesWindStats(soortId, filterSiteId, filterYear)
            } else {
                emptyList()
            }
            
            withContext(Dispatchers.Main) {
                ensureWindChartsCreated()

                // 1. Globale Jaartrend Grafiek (Gefilterd op Seizoen)
                val rgGlobalSeason = findViewById<RadioGroup>(R.id.rgGlobalSeason)
                val globalSeasonFilter = when (rgGlobalSeason?.checkedRadioButtonId) {
                    R.id.rbGlobalSpring -> 1..6
                    R.id.rbGlobalAutumn -> 7..12
                    else -> 1..12
                }

                var sumFullYear = 0L
                var sumSpring = 0L
                var sumAutumn = 0L

                val globalWeekAantal = FloatArray(53)
                val globalWeekTerug = FloatArray(53)
                var globalSumAantal = 0L
                var globalSumTerug = 0L

                stats.forEach { row ->
                    if (row.week in 1..52) {
                        val rowTotal = row.totalAantal + row.totalTerug
                        sumFullYear += rowTotal
                        val approxMonth = ((row.week - 1) / 4.33).toInt() + 1
                        if (approxMonth <= 6) {
                            sumSpring += rowTotal
                        } else {
                            sumAutumn += rowTotal
                        }

                        if (approxMonth in globalSeasonFilter) {
                            globalWeekAantal[row.week] += row.totalAantal.toFloat()
                            globalWeekTerug[row.week] += row.totalTerug.toFloat()
                            globalSumAantal += row.totalAantal
                            globalSumTerug += row.totalTerug
                        }
                    }
                }

                val tvGlobalTotalCount = findViewById<TextView>(R.id.tvGlobalTotalCount)
                tvGlobalTotalCount?.text = String.format(
                    Locale.getDefault(),
                    "Totaal: %,d ex.  |  Voorjaar: %,d ex.  |  Najaar: %,d ex.",
                    sumFullYear,
                    sumSpring,
                    sumAutumn
                )

                tvGlobalChartHeader?.text = String.format(
                    Locale.getDefault(),
                    "🌐 Globale Jaartrend (Trek: %d, Terug: %d)",
                    globalSumAantal,
                    globalSumTerug
                )

                val showTrek = cbGlobalShowTrek?.isChecked ?: true
                val showReturn = cbGlobalShowReturn?.isChecked ?: true

                val seriesGlobalAantal = if (showTrek) globalWeekAantal.toList() else List(53) { 0f }
                val seriesGlobalTerug = if (showReturn) globalWeekTerug.toList() else List(53) { 0f }

                globalChartProducer.runTransaction {
                    lineSeries {
                        series(seriesGlobalTerug)
                        series(seriesGlobalAantal)
                    }
                }

                // 2. De 16 Windroos Grafieken
                windDirections.forEach { dir ->
                    val binding = chartBindings[dir] ?: return@forEach
                    
                    val seasonFilter = when (binding.rgSeason.checkedRadioButtonId) {
                        R.id.rbSpring -> 1..6
                        R.id.rbAutumn -> 7..12
                        else -> 1..12
                    }

                    val filteredStats = stats.filter { row ->
                        isWindDirectionMatch(row.windrichting, dir)
                    }

                    val weekAantal = FloatArray(53)
                    val weekTerug = FloatArray(53)
                    val weekWindAvg = FloatArray(53)
                    var sumAantal = 0L
                    var sumTerug = 0L

                    filteredStats.forEach { row ->
                        // Determine month from week (approximate is fine for filtering)
                        val approxMonth = ((row.week - 1) / 4.33).toInt() + 1
                        if (approxMonth in seasonFilter && row.week in 1..52) {
                            weekAantal[row.week] = row.totalAantal.toFloat()
                            weekTerug[row.week] = row.totalTerug.toFloat()
                            weekWindAvg[row.week] = row.avgWindForce
                            sumAantal += row.totalAantal
                            sumTerug += row.totalTerug
                        }
                    }

                    binding.headerView.text = String.format(Locale.getDefault(), "%s (Trek: %d, Terug: %d)", dir, sumAantal, sumTerug)
                    updateChart(binding, weekAantal, weekTerug, weekWindAvg)
                }
            }
        }
    }

    private fun ensureWindChartsCreated() {
        if (chartBindings.isNotEmpty()) return
        gridWindCharts.removeAllViews()
        windDirections.forEach { dir ->
            val view = LayoutInflater.from(this).inflate(R.layout.item_wind_chart_card, gridWindCharts, false)
            val binding = WindChartBinding(
                view.findViewById(R.id.tvDirectionHeader),
                view.findViewById(R.id.chartDirection),
                CartesianChartModelProducer(),
                view.findViewById(R.id.cbShowReturn),
                view.findViewById(R.id.cbShowTrek),
                view.findViewById(R.id.cbShowWind), // NU TOEGEVOEGD
                view.findViewById(R.id.rgSeason)
            )
            binding.headerView.text = dir
            
            val colorAantal = VicoLineChartHelper.getColorTrek(this)
            val colorTerug = VicoLineChartHelper.getColorTerug(this)
            val colorWind = VicoLineChartHelper.getColorWind(this)
            
            // DYNAMISCHE KLEUREN TOEPASSEN OP CHECKBOXEN
            binding.cbShowTrek.buttonTintList = android.content.res.ColorStateList.valueOf(colorAantal)
            binding.cbShowTrek.setTextColor(colorAantal)
            
            binding.cbShowReturn.buttonTintList = android.content.res.ColorStateList.valueOf(colorTerug)
            binding.cbShowReturn.setTextColor(colorTerug)

            binding.cbShowWind.buttonTintList = android.content.res.ColorStateList.valueOf(colorWind)
            binding.cbShowWind.setTextColor(colorWind)

            setupSingleChart(binding.chartView, binding.producer)
            
            val btnExport = view.findViewById<View>(R.id.btnExportChart)
            val performWindExport = {
                val speciesName = atvSoortZoeken.text?.toString()?.ifBlank { selectedSoortId ?: "Soort" } ?: "Soort"
                val siteName = spinnerSiteFilter.selectedItem?.toString()?.ifBlank { "AlleTelposten" } ?: "AlleTelposten"

                lifecycleScope.launch {
                    ChartExportHelper.exportCardToHighResPng(
                        context = this@DatabaseSoortOverzichtActiviteit,
                        cardView = view,
                        speciesName = speciesName,
                        siteName = siteName,
                        chartType = "Wind_$dir"
                    )
                }
            }

            btnExport?.setOnClickListener { performWindExport() }
            view.setOnLongClickListener {
                performWindExport()
                true
            }

            val listener = { _: View? -> prepareAndShowCharts() }
            binding.cbShowTrek.setOnClickListener(listener)
            binding.cbShowReturn.setOnClickListener(listener)
            binding.cbShowWind.setOnClickListener(listener) // LUISTER NAAR WIND TOGGLE
            binding.rgSeason.setOnCheckedChangeListener { _, _ -> prepareAndShowCharts() }
            
            chartBindings[dir] = binding

            val cols = gridWindCharts.columnCount
            if (cols > 1) {
                val params = GridLayout.LayoutParams().apply {
                    width = 0
                    height = ViewGroup.LayoutParams.WRAP_CONTENT
                    columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f)
                    rowSpec = GridLayout.spec(GridLayout.UNDEFINED)
                    setMargins(6, 6, 6, 6)
                }
                view.layoutParams = params
            } else {
                val params = GridLayout.LayoutParams().apply {
                    width = ViewGroup.LayoutParams.MATCH_PARENT
                    height = ViewGroup.LayoutParams.WRAP_CONTENT
                    setMargins(0, 0, 0, 12)
                }
                view.layoutParams = params
            }

            gridWindCharts.addView(view)
        }
    }

    private fun setupSingleChart(chartView: CartesianChartView, producer: CartesianChartModelProducer) {
        chartView.modelProducer = producer
        val bgColor = ContextCompat.getColor(this, R.color.grafiek_achtergrondkleur)
        chartView.setBackgroundColor(bgColor)
        
        val colorAantal = VicoLineChartHelper.getColorTrek(this)
        val colorTerug = VicoLineChartHelper.getColorTerug(this)
        val colorWind = VicoLineChartHelper.getColorWind(this)
        val thickness = VicoLineChartHelper.getLineThicknessDp(this)

        chartView.zoomHandler = ZoomHandler(zoomEnabled = false, initialZoom = Zoom.Content)
        chartView.scrollHandler = ScrollHandler(scrollEnabled = false)

        chartView.chart = CartesianChart(
            layers = arrayOf(
                // 1. Windkracht (Achtergrondlaag)
                VicoLineChartProducer.createBeaufortLayer(this, colorWind),
                // 2. Vogel-aantallen (Voorgrondlaag)
                LineCartesianLayer(
                    lineProvider = LineCartesianLayer.LineProvider.series(
                        LineCartesianLayer.Line(
                            fill = LineCartesianLayer.LineFill.single(Fill(colorTerug)),
                            thicknessDp = thickness
                        ), // Midden
                        LineCartesianLayer.Line(
                            fill = LineCartesianLayer.LineFill.single(Fill(colorAantal)),
                            thicknessDp = thickness
                        )  // Helemaal voor
                    ),
                    verticalAxisPosition = Axis.Position.Vertical.Start
                )
            ),
            startAxis = VerticalAxis.start(label = VicoLineChartHelper.whiteAxisLabel),
            endAxis = VerticalAxis.end(
                label = VicoLineChartHelper.whiteAxisLabel,
                valueFormatter = { _, v, _ -> String.format(Locale.getDefault(), "%.0fbf", v) },
                itemPlacer = VerticalAxis.ItemPlacer.step({ 1.0 })
            ),
            bottomAxis = VicoLineChartHelper.createMonthLabelAxis()
        )
    }

    private fun updateChart(binding: WindChartBinding, aantal: FloatArray, terug: FloatArray, wind: FloatArray) {
        val seriesAantal = if (binding.cbShowTrek.isChecked) aantal.toList() else List(53) { 0f }
        val seriesTerug = if (binding.cbShowReturn.isChecked) terug.toList() else List(53) { 0f }
        val seriesWind = if (binding.cbShowWind.isChecked) wind.toList() else List(53) { 0f }
        
        lifecycleScope.launch {
            binding.producer.runTransaction {
                // Layer 0: Wind
                lineSeries { series(seriesWind) }
                // Layer 1: Terug & Aantal (volgorde bepaalt stapeling binnen laag)
                lineSeries {
                    series(seriesTerug)
                    series(seriesAantal)
                }
            }
        }
    }

    private class SimpleWaarnemingAdapter : RecyclerView.Adapter<SimpleWaarnemingAdapter.VH>() {
        private var items = listOf<com.yvesds.vt5.core.database.dao.WaarnemingWithHeaderInfo>()
        private var speciesName: String = ""

        fun submitList(newItems: List<com.yvesds.vt5.core.database.dao.WaarnemingWithHeaderInfo>, name: String) {
            items = newItems
            speciesName = name
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = VH(LayoutInflater.from(parent.context).inflate(R.layout.item_db_waarneming, parent, false))
        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            val readableTime = SpeciesNameResolver.formatTimestamp(item.begintijd)
            holder.tvIndex.text = (position + 1).toString()
            holder.tvSoortNaam.text = speciesName
            holder.tvDetails.text = "${item.telpostid} | ${item.tellingid} | $readableTime"
            holder.tvAantal.text = item.aantal
            holder.tvAantalTerug.text = item.aantalterug
        }
        override fun getItemCount() = items.size
        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val tvIndex = v.findViewById<TextView>(R.id.tvIndex)
            val tvSoortNaam = v.findViewById<TextView>(R.id.tvSoortNaam)
            val tvDetails = v.findViewById<TextView>(R.id.tvDetails)
            val tvAantal = v.findViewById<TextView>(R.id.tvAantal)
            val tvAantalTerug = v.findViewById<TextView>(R.id.tvAantalTerug)
        }
    }

    private data class WindChartBinding(
        val headerView: TextView,
        val chartView: CartesianChartView,
        val producer: CartesianChartModelProducer,
        val cbShowReturn: CheckBox,
        val cbShowTrek: CheckBox,
        val cbShowWind: CheckBox,
        val rgSeason: RadioGroup
    )
}

/** Helper om Beaufort laag op de achtergrond te plaatsen zonder de as-schaling van de vogel-aantallen te verstoren */
object VicoLineChartProducer {
    fun createBeaufortLayer(context: android.content.Context, color: Int): LineCartesianLayer {
        return LineCartesianLayer(
            lineProvider = LineCartesianLayer.LineProvider.series(
                LineCartesianLayer.Line(
                    fill = LineCartesianLayer.LineFill.single(Fill(color)),
                    thicknessDp = VicoLineChartHelper.getLineThicknessDp(context)
                )
            ),
            rangeProvider = com.patrykandpatrick.vico.core.cartesian.data.CartesianLayerRangeProvider.fixed(minY = 0.0, maxY = 13.0),
            verticalAxisPosition = Axis.Position.Vertical.End
        )
    }
}
