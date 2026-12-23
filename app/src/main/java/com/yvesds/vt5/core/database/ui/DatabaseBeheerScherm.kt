package com.yvesds.vt5.core.database.ui

import android.app.Dialog
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.room.withTransaction
import androidx.viewpager2.widget.ViewPager2
import com.patrykandpatrick.vico.core.cartesian.CartesianChart
import com.patrykandpatrick.vico.core.cartesian.Zoom
import com.patrykandpatrick.vico.core.cartesian.axis.Axis
import com.patrykandpatrick.vico.core.cartesian.axis.VerticalAxis
import com.patrykandpatrick.vico.core.cartesian.data.CartesianChartModelProducer
import com.patrykandpatrick.vico.core.cartesian.data.CartesianValueFormatter
import com.patrykandpatrick.vico.core.cartesian.data.lineSeries
import com.patrykandpatrick.vico.core.common.component.TextComponent
import com.patrykandpatrick.vico.views.cartesian.ScrollHandler
import com.patrykandpatrick.vico.views.cartesian.ZoomHandler
import com.yvesds.vt5.R
import com.yvesds.vt5.core.database.VoiceTallyDatabase
import com.yvesds.vt5.core.opslag.AppDataStore
import com.yvesds.vt5.core.opslag.EffortStore
import com.yvesds.vt5.core.opslag.ErrorLogger
import com.yvesds.vt5.core.opslag.FileLogger
import com.yvesds.vt5.core.ui.ChartExportHelper
import com.yvesds.vt5.core.ui.DialogStyler
import com.yvesds.vt5.core.ui.FloatingInfoDialog
import com.yvesds.vt5.core.ui.ProgressDialogHelper
import com.yvesds.vt5.databinding.ItemDbTabelBinding
import com.yvesds.vt5.databinding.ItemDbYearTileBinding
import com.yvesds.vt5.databinding.PageDbChartMultiYearBinding
import com.yvesds.vt5.databinding.PageDbChartSpeciesBinding
import com.yvesds.vt5.databinding.PageDbChartWeekBinding
import com.yvesds.vt5.databinding.SchermDatabaseBeheerBinding
import com.yvesds.vt5.features.serverdata.model.ServerDataCache
import com.yvesds.vt5.features.telling.TellingRecoveryManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.abs

/**
 * DatabaseBeheerScherm - Beheert database-overzichten, swipebare week-/meerjarengrafieken,
 * herstelscans voor back-ups en resets.
 */
class DatabaseBeheerScherm : AppCompatActivity() {

    companion object {
        private const val TAG = "DatabaseBeheerScherm"
        const val PREF_BATCH_IMPORT_ACTIVE = "pref_batch_import_active"
    }

    private lateinit var binding: SchermDatabaseBeheerBinding
    private lateinit var database: VoiceTallyDatabase
    private lateinit var fileLogger: FileLogger
    private lateinit var chartPagerAdapter: DatabaseChartPagerAdapter

    private val weekModelProducer = CartesianChartModelProducer()
    private val multiYearTopProducer = CartesianChartModelProducer()
    private val multiYearRateProducer = CartesianChartModelProducer()
    private val speciesTopProducer = CartesianChartModelProducer()
    private val speciesRateProducer = CartesianChartModelProducer()

    private var availableSiteIds: List<String?> = listOf(null) // null = Alle Telposten
    private var availableSpecies: List<SpeciesFilterOption> = emptyList()
    private var selectedSpeciesId: String? = null
    private var selectedSpeciesName: String = ""
    private var selectedSpeciesSeason: SpeciesSeason = SpeciesSeason.YEAR
    private var speciesShowTrefkans = false
    private var speciesFilterMinEffort = false

    private var weekChartJob: Job? = null
    private var multiYearChartJob: Job? = null
    private var speciesListJob: Job? = null
    private var speciesChartJob: Job? = null
    private var tableRefreshJob: Job? = null
    private var activeProgressDialog: Dialog? = null
    private var isBusy = false
    private var skipNextOnResumeRefresh = true

    private var showWeekBirds = true
    private var showWeekSessions = true
    private var showYearBirds = true
    private var showYearSessions = true
    private var showYearBirdsPerHour = true
    private var showSpeciesBirds = true
    private var showSpeciesSecondary = true
    private var showSpeciesRate = true
    private var showSpeciesTrend = true

    private val isTabletLayout: Boolean
        get() = resources.configuration.smallestScreenWidthDp >= 600

    private val chartPageChangeCallback = object : ViewPager2.OnPageChangeCallback() {
        override fun onPageSelected(position: Int) {
            updateChartPageIndicators(position)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = SchermDatabaseBeheerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        database = VoiceTallyDatabase.getDatabase(this)
        fileLogger = FileLogger(this)

        setupChartPager()
        loadSitesForFilter()
        setupListeners()
        setupYearFilter()

        refreshTableList()
        refreshAllCharts()
    }

    override fun onResume() {
        super.onResume()
        if (skipNextOnResumeRefresh) {
            skipNextOnResumeRefresh = false
            return
        }
        if (!isBusy) {
            refreshTableList()
            refreshAllCharts()
        }
    }

    override fun onDestroy() {
        binding.viewPagerCharts.unregisterOnPageChangeCallback(chartPageChangeCallback)
        weekChartJob?.cancel()
        multiYearChartJob?.cancel()
        speciesListJob?.cancel()
        speciesChartJob?.cancel()
        tableRefreshJob?.cancel()
        ProgressDialogHelper.dismissSafely(activeProgressDialog)
        activeProgressDialog = null
        super.onDestroy()
    }

    private fun setupChartPager() {
        chartPagerAdapter = DatabaseChartPagerAdapter(
            onWeekPageReady = { pageBinding ->
                setupWeekChartPage(pageBinding)
                refreshWeekChartData()
            },
            onMultiYearPageReady = { pageBinding ->
                setupMultiYearChartPage(pageBinding)
                refreshMultiYearChartData()
            },
            onSpeciesPageReady = { pageBinding ->
                setupSpeciesChartPage(pageBinding)
                if (availableSpecies.isNotEmpty()) {
                    bindSpeciesDropdown(pageBinding)
                    refreshSpeciesChartData()
                }
            },
        )
        binding.viewPagerCharts.apply {
            adapter = chartPagerAdapter
            offscreenPageLimit = 2
            registerOnPageChangeCallback(chartPageChangeCallback)
        }
        updateChartPageIndicators(DatabaseChartPagerAdapter.PAGE_WEEK)
    }

    private fun setupListeners() {
        binding.btnChartTabWeek.setOnClickListener {
            binding.viewPagerCharts.setCurrentItem(DatabaseChartPagerAdapter.PAGE_WEEK, true)
        }
        binding.btnChartTabMultiYear.setOnClickListener {
            binding.viewPagerCharts.setCurrentItem(DatabaseChartPagerAdapter.PAGE_MULTI_YEAR, true)
        }
        binding.btnChartTabSpecies.setOnClickListener {
            binding.viewPagerCharts.setCurrentItem(DatabaseChartPagerAdapter.PAGE_SPECIES, true)
        }

        binding.spinnerSiteFilter.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                refreshAllCharts()
            }

            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }

        binding.btnTerug.setOnClickListener { finish() }

        binding.btnInfoDatabaseBeheer.setOnClickListener {
            showChartsInfoDialog()
        }

        binding.btnTellingenLijst.setOnClickListener {
            if (!isBusy) {
                startActivity(Intent(this, DatabaseTellingLijstActiviteit::class.java))
            }
        }

        binding.btnScanBackups.setOnClickListener {
            scanAndRecoverBackups()
        }

        binding.btnResetDatabase.setOnClickListener {
            if (!isBusy) {
                startDoubleResetConfirmation(
                    targetName = getString(R.string.db_beheer_full_database_target),
                    warningMessage = getString(R.string.db_beheer_clear_full_db_msg),
                    onConfirm = ::performFullDatabaseReset,
                )
            }
        }

        binding.btnExportMainChart.setOnClickListener {
            val siteName = binding.spinnerSiteFilter.selectedItem
                ?.toString()
                ?.ifBlank { getString(R.string.db_telling_filter_site_all) }
                ?: getString(R.string.db_telling_filter_site_all)
            val (speciesLabel, chartType) = when (binding.viewPagerCharts.currentItem) {
                DatabaseChartPagerAdapter.PAGE_MULTI_YEAR -> "TellingenOverzicht" to "MeerjarenTrends"
                DatabaseChartPagerAdapter.PAGE_SPECIES -> selectedSpeciesName.ifBlank { "Soort" } to "SoortEvolutie"
                else -> "TellingenOverzicht" to "WeekTrends"
            }

            lifecycleScope.launch {
                ChartExportHelper.exportCardToHighResPng(
                    context = this@DatabaseBeheerScherm,
                    cardView = binding.cardMainChart,
                    speciesName = speciesLabel,
                    siteName = siteName,
                    chartType = chartType,
                )
            }
        }
    }

    private fun updateChartPageIndicators(position: Int) {
        binding.tvChartCardTitle.setText(
            when (position) {
                DatabaseChartPagerAdapter.PAGE_MULTI_YEAR -> R.string.db_beheer_chart_multiyear_title
                DatabaseChartPagerAdapter.PAGE_SPECIES -> R.string.db_beheer_chart_species_title
                else -> R.string.db_beheer_chart_overview_title
            },
        )

        val whiteColor = ContextCompat.getColor(this, R.color.vt5_white)
        val subtitleColor = ContextCompat.getColor(this, R.color.vt5_glass_subtitle_text)

        val tabs = listOf(
            binding.btnChartTabWeek to DatabaseChartPagerAdapter.PAGE_WEEK,
            binding.btnChartTabMultiYear to DatabaseChartPagerAdapter.PAGE_MULTI_YEAR,
            binding.btnChartTabSpecies to DatabaseChartPagerAdapter.PAGE_SPECIES,
        )
        tabs.forEach { (tab, pageIdx) ->
            val active = position == pageIdx
            tab.setBackgroundResource(
                if (active) R.drawable.bg_vt5_glass_chip_active else R.drawable.bg_vt5_glass_chip_inactive,
            )
            tab.setTextColor(if (active) whiteColor else subtitleColor)
        }

        val activeWidthDp = if (isTabletLayout) 22 else 18
        val inactiveWidthDp = if (isTabletLayout) 10 else 8
        val dots = listOf(
            binding.dotChartPage0 to DatabaseChartPagerAdapter.PAGE_WEEK,
            binding.dotChartPage1 to DatabaseChartPagerAdapter.PAGE_MULTI_YEAR,
            binding.dotChartPage2 to DatabaseChartPagerAdapter.PAGE_SPECIES,
        )
        dots.forEach { (dot, pageIdx) ->
            val active = position == pageIdx
            dot.setBackgroundResource(
                if (active) R.drawable.bg_vt5_glass_chip_active else R.drawable.bg_vt5_glass_chip_inactive,
            )
            setViewWidthDp(dot, if (active) activeWidthDp else inactiveWidthDp)
        }

        binding.tvChartSwipeHint.setText(R.string.db_beheer_swipe_to_species)
    }

    private fun setViewWidthDp(view: View, widthDp: Int) {
        val widthPx = (widthDp * resources.displayMetrics.density).toInt()
        val params = view.layoutParams
        if (params.width != widthPx) {
            params.width = widthPx
            view.layoutParams = params
        }
    }

    private fun setupWeekChartPage(pageBinding: PageDbChartWeekBinding) {
        val colorBirds = VicoLineChartHelper.getColorTrek(this)
        val colorSessions = VicoLineChartHelper.getColorWind(this)

        pageBinding.cbShowAantallen.buttonTintList = ColorStateList.valueOf(colorBirds)
        pageBinding.cbShowAantallen.setTextColor(colorBirds)
        pageBinding.cbShowAantallen.isChecked = showWeekBirds

        pageBinding.cbShowTellingen.buttonTintList = ColorStateList.valueOf(colorSessions)
        pageBinding.cbShowTellingen.setTextColor(colorSessions)
        pageBinding.cbShowTellingen.isChecked = showWeekSessions

        pageBinding.chartActivity.apply {
            modelProducer = weekModelProducer
            zoomHandler = ZoomHandler(zoomEnabled = false, initialZoom = Zoom.Content)
            scrollHandler = ScrollHandler(scrollEnabled = false)
        }
        applyWeekChartLayers(pageBinding)

        pageBinding.cbShowAantallen.setOnCheckedChangeListener { _, isChecked ->
            showWeekBirds = isChecked
            applyWeekChartLayers(pageBinding)
            refreshWeekChartData()
        }
        pageBinding.cbShowTellingen.setOnCheckedChangeListener { _, isChecked ->
            showWeekSessions = isChecked
            applyWeekChartLayers(pageBinding)
            refreshWeekChartData()
        }
    }

    private fun applyWeekChartLayers(pageBinding: PageDbChartWeekBinding) {
        val colorBirds = VicoLineChartHelper.getColorTrek(this)
        val colorSessions = VicoLineChartHelper.getColorWind(this)
        val thickness = VicoLineChartHelper.getLineThicknessDp(this)

        val birdFormatter = CartesianValueFormatter { _, value, _ ->
            DatabaseMultiYearStatsCalculator.formatCompactCount(value)
        }

        val birdLayer = VicoLineChartHelper.createToggleableLineLayer(
            color = colorBirds,
            thicknessDp = thickness,
            visible = showWeekBirds,
            verticalAxisPosition = Axis.Position.Vertical.Start,
        )
        val sessionLayer = VicoLineChartHelper.createToggleableLineLayer(
            color = colorSessions,
            thicknessDp = thickness,
            visible = showWeekSessions,
            verticalAxisPosition = Axis.Position.Vertical.End,
        )

        pageBinding.chartActivity.chart = CartesianChart(
            layers = arrayOf(birdLayer, sessionLayer),
            startAxis = VerticalAxis.start(
                label = TextComponent(color = Color.WHITE, textSizeSp = 9f),
                valueFormatter = birdFormatter,
                itemPlacer = VerticalAxis.ItemPlacer.count(count = { 6 }),
            ),
            endAxis = VerticalAxis.end(
                label = TextComponent(color = Color.WHITE, textSizeSp = 9f),
                valueFormatter = CartesianValueFormatter { _, value, _ ->
                    String.format(Locale.getDefault(), "%.0f", value)
                },
            ),
            bottomAxis = VicoLineChartHelper.createMonthLabelAxis(VicoLineChartHelper.whiteAxisLabel),
        )
    }

    private fun setupMultiYearChartPage(pageBinding: PageDbChartMultiYearBinding) {
        val colorBirds = VicoLineChartHelper.getColorTrek(this)
        val colorSessions = VicoLineChartHelper.getColorWind(this)
        val colorRate = ContextCompat.getColor(this, R.color.vt5_orange)

        pageBinding.cbYearShowAantallen.buttonTintList = ColorStateList.valueOf(colorBirds)
        pageBinding.cbYearShowAantallen.setTextColor(colorBirds)
        pageBinding.cbYearShowAantallen.isChecked = showYearBirds

        pageBinding.cbYearShowTellingen.buttonTintList = ColorStateList.valueOf(colorSessions)
        pageBinding.cbYearShowTellingen.setTextColor(colorSessions)
        pageBinding.cbYearShowTellingen.isChecked = showYearSessions

        pageBinding.cbYearShowBirdsPerHour.buttonTintList = ColorStateList.valueOf(colorRate)
        pageBinding.cbYearShowBirdsPerHour.setTextColor(colorRate)
        pageBinding.cbYearShowBirdsPerHour.isChecked = showYearBirdsPerHour

        pageBinding.chartMultiYearTop.apply {
            modelProducer = multiYearTopProducer
            zoomHandler = ZoomHandler(zoomEnabled = false, initialZoom = Zoom.Content)
            scrollHandler = ScrollHandler(scrollEnabled = false)
        }
        pageBinding.chartMultiYearRate.apply {
            modelProducer = multiYearRateProducer
            zoomHandler = ZoomHandler(zoomEnabled = false, initialZoom = Zoom.Content)
            scrollHandler = ScrollHandler(scrollEnabled = false)
        }
        updateMultiYearChartVisibility(pageBinding)

        val listener = { _: View ->
            showYearBirds = pageBinding.cbYearShowAantallen.isChecked
            showYearSessions = pageBinding.cbYearShowTellingen.isChecked
            showYearBirdsPerHour = pageBinding.cbYearShowBirdsPerHour.isChecked
            updateMultiYearChartVisibility(pageBinding)
            refreshMultiYearChartData()
        }
        pageBinding.cbYearShowAantallen.setOnClickListener(listener)
        pageBinding.cbYearShowTellingen.setOnClickListener(listener)
        pageBinding.cbYearShowBirdsPerHour.setOnClickListener(listener)
    }

    private fun updateMultiYearChartVisibility(pageBinding: PageDbChartMultiYearBinding) {
        val showTop = showYearBirds || showYearSessions || !showYearBirdsPerHour
        val showBottom = showYearBirdsPerHour
        pageBinding.chartMultiYearTop.isVisible = showTop
        pageBinding.chartMultiYearRate.isVisible = showBottom
        pageBinding.spacerMultiYearCharts.isVisible = showTop && showBottom
    }

    private fun applyMultiYearCharts(
        pageBinding: PageDbChartMultiYearBinding,
        summary: MultiYearSummary,
    ) {
        val colorBirds = VicoLineChartHelper.getColorTrek(this)
        val colorSessions = VicoLineChartHelper.getColorWind(this)
        val colorRate = ContextCompat.getColor(this, R.color.vt5_orange)
        val thickness = VicoLineChartHelper.getLineThicknessDp(this)
        val yearSpacing = VicoLineChartHelper.computeYearAxisSpacing(summary.spanYears, isTabletLayout)

        val birdLayer = VicoLineChartHelper.createToggleableLineLayer(
            color = colorBirds,
            thicknessDp = thickness,
            visible = showYearBirds,
            verticalAxisPosition = Axis.Position.Vertical.Start,
        )
        val sessionLayer = VicoLineChartHelper.createToggleableLineLayer(
            color = colorSessions,
            thicknessDp = thickness,
            visible = showYearSessions,
            verticalAxisPosition = Axis.Position.Vertical.End,
        )

        pageBinding.chartMultiYearTop.chart = CartesianChart(
            layers = arrayOf(birdLayer, sessionLayer),
            startAxis = VerticalAxis.start(
                label = TextComponent(color = Color.WHITE, textSizeSp = 9f),
                valueFormatter = CartesianValueFormatter { _, value, _ ->
                    DatabaseMultiYearStatsCalculator.formatCompactCount(value)
                },
                itemPlacer = VerticalAxis.ItemPlacer.count(count = { 5 }),
            ),
            endAxis = VerticalAxis.end(
                label = TextComponent(color = Color.WHITE, textSizeSp = 9f),
                valueFormatter = CartesianValueFormatter { _, value, _ ->
                    String.format(Locale.getDefault(), "%.0f", value)
                },
                itemPlacer = VerticalAxis.ItemPlacer.count(count = { 5 }),
            ),
            bottomAxis = if (showYearBirdsPerHour) {
                VicoLineChartHelper.createYearTickOnlyAxis(yearSpacing)
            } else {
                VicoLineChartHelper.createYearLabelAxis(
                    spacing = yearSpacing,
                    label = VicoLineChartHelper.whiteAxisLabel,
                )
            },
        )

        val rateLayer = VicoLineChartHelper.createToggleableLineLayer(
            color = colorRate,
            thicknessDp = (thickness + 0.5f).coerceAtLeast(1.8f),
            visible = showYearBirdsPerHour,
            verticalAxisPosition = null,
        )
        val rateFormatter = CartesianValueFormatter { _, value, _ ->
            DatabaseMultiYearStatsCalculator.formatRatePerHour(value)
        }
        val avgDecorations = if (summary.totalEffortHours > 0.0 && summary.avgBirdsPerHour > 0.0) {
            val avgHourText = DatabaseMultiYearStatsCalculator.formatRatePerHour(summary.avgBirdsPerHour)
            listOf(
                VicoLineChartHelper.createAverageHorizontalLine(
                    averageValue = summary.avgBirdsPerHour,
                    labelText = getString(R.string.db_beheer_multiyear_kpi_avg_hour, avgHourText),
                    lineColor = Color.argb(190, 56, 189, 248),
                    labelColor = ContextCompat.getColor(this, R.color.vt5_glass_cyan_bright),
                ),
            )
        } else {
            emptyList()
        }

        // Zowel links als rechts identieke Y-as voor strakke horizontale uitlijning met de bovengrafiek
        pageBinding.chartMultiYearRate.chart = CartesianChart(
            layers = arrayOf(rateLayer),
            startAxis = VerticalAxis.start(
                label = TextComponent(color = Color.WHITE, textSizeSp = 9f),
                valueFormatter = rateFormatter,
                itemPlacer = VerticalAxis.ItemPlacer.count(count = { 5 }),
            ),
            endAxis = VerticalAxis.end(
                label = TextComponent(color = Color.WHITE, textSizeSp = 9f),
                valueFormatter = rateFormatter,
                itemPlacer = VerticalAxis.ItemPlacer.count(count = { 5 }),
            ),
            bottomAxis = VicoLineChartHelper.createYearLabelAxis(
                spacing = yearSpacing,
                label = VicoLineChartHelper.whiteAxisLabel,
            ),
            decorations = avgDecorations,
        )
    }

    private fun loadSitesForFilter() {
        lifecycleScope.launch {
            val snapshot = try {
                withContext(Dispatchers.IO) { ServerDataCache.getOrLoad(applicationContext) }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                ErrorLogger.logError(
                    context = applicationContext,
                    tag = TAG,
                    message = "Fout bij laden van telposten voor grafiekfilter",
                    throwable = e,
                )
                null
            }

            val siteLabels = mutableListOf(getString(R.string.db_telling_filter_site_all))
            val siteIds = mutableListOf<String?>(null)

            snapshot?.sitesById?.values
                ?.sortedBy { it.telpostnaam }
                ?.forEach { site ->
                    siteLabels.add("${site.telpostnaam} (${site.telpostid})")
                    siteIds.add(site.telpostid)
                }

            availableSiteIds = siteIds.toList()

            val adapter = ArrayAdapter(
                this@DatabaseBeheerScherm,
                R.layout.item_vt5_glass_dropdown,
                siteLabels,
            ).apply {
                setDropDownViewResource(R.layout.item_vt5_glass_dropdown)
            }
            binding.spinnerSiteFilter.adapter = adapter
        }
    }

    private fun showChartsInfoDialog() {
        if (isFinishing || isDestroyed) return
        val styledBody = FloatingInfoDialog.buildBodyWithInlineIcons(
            context = this,
            rawText = getString(R.string.db_beheer_info_body),
            iconTokens = emptyMap(),
            sectionHeadings = listOf(
                getString(R.string.db_beheer_info_heading_usage),
                getString(R.string.db_beheer_info_heading_week),
                getString(R.string.db_beheer_info_heading_multiyear),
                getString(R.string.db_beheer_info_heading_species),
            ),
        )
        FloatingInfoDialog.show(
            context = this,
            title = getString(R.string.db_beheer_info_title),
            bodyText = styledBody,
            iconResId = R.drawable.ic_info_circle_exclamation,
            headerDrawableResId = R.drawable.kraanvogels_bckgrnd,
            closeButtonText = getString(R.string.sluiten),
        )
    }

    private fun refreshAllCharts() {
        // Jaren eerst laden (per telpost), daarna pas de grafieken verversen -> geen race.
        loadRelevantYears(thenRefresh = true)
    }

    private fun refreshChartsOnly() {
        refreshWeekChartData()
        refreshMultiYearChartData()
        loadSpeciesForFilter()
    }

    private fun setupSpeciesChartPage(pageBinding: PageDbChartSpeciesBinding) {
        val colorBirds = VicoLineChartHelper.getColorTrek(this)
        val colorSecondary = VicoLineChartHelper.getColorWind(this)
        val colorRate = ContextCompat.getColor(this, R.color.vt5_orange)
        val colorTrend = ContextCompat.getColor(this, R.color.vt5_glass_cyan_bright)

        pageBinding.cbSpeciesShowAantallen.buttonTintList = ColorStateList.valueOf(colorBirds)
        pageBinding.cbSpeciesShowAantallen.setTextColor(colorBirds)
        pageBinding.cbSpeciesShowAantallen.isChecked = showSpeciesBirds

        pageBinding.cbSpeciesShowSecondary.buttonTintList = ColorStateList.valueOf(colorSecondary)
        pageBinding.cbSpeciesShowSecondary.setTextColor(colorSecondary)
        pageBinding.cbSpeciesShowSecondary.isChecked = showSpeciesSecondary

        pageBinding.cbSpeciesShowRate.buttonTintList = ColorStateList.valueOf(colorRate)
        pageBinding.cbSpeciesShowRate.setTextColor(colorRate)
        pageBinding.cbSpeciesShowRate.isChecked = showSpeciesRate

        pageBinding.cbSpeciesShowTrend.buttonTintList = ColorStateList.valueOf(colorTrend)
        pageBinding.cbSpeciesShowTrend.setTextColor(colorTrend)
        pageBinding.cbSpeciesShowTrend.isChecked = showSpeciesTrend

        pageBinding.chartSpeciesTop.apply {
            modelProducer = speciesTopProducer
            zoomHandler = ZoomHandler(zoomEnabled = false, initialZoom = Zoom.Content)
            scrollHandler = ScrollHandler(scrollEnabled = false)
        }
        pageBinding.chartSpeciesRate.apply {
            modelProducer = speciesRateProducer
            zoomHandler = ZoomHandler(zoomEnabled = false, initialZoom = Zoom.Content)
            scrollHandler = ScrollHandler(scrollEnabled = false)
        }

        pageBinding.btnSeasonYear.setOnClickListener {
            selectedSpeciesSeason = SpeciesSeason.YEAR
            updateSpeciesSeasonPills(pageBinding)
            refreshSpeciesChartData()
        }
        pageBinding.btnSeasonSpring.setOnClickListener {
            selectedSpeciesSeason = SpeciesSeason.SPRING
            updateSpeciesSeasonPills(pageBinding)
            refreshSpeciesChartData()
        }
        pageBinding.btnSeasonAutumn.setOnClickListener {
            selectedSpeciesSeason = SpeciesSeason.AUTUMN
            updateSpeciesSeasonPills(pageBinding)
            refreshSpeciesChartData()
        }

        pageBinding.btnSpeciesToggleTrefkans.setOnClickListener {
            speciesShowTrefkans = !speciesShowTrefkans
            updateSpeciesOptionPills(pageBinding)
            updateSpeciesChartVisibility(pageBinding)
            refreshSpeciesChartData()
        }
        pageBinding.btnSpeciesToggleEffortFilter.setOnClickListener {
            speciesFilterMinEffort = !speciesFilterMinEffort
            updateSpeciesOptionPills(pageBinding)
            refreshSpeciesChartData()
        }

        val checkboxListener = { _: View ->
            showSpeciesBirds = pageBinding.cbSpeciesShowAantallen.isChecked
            showSpeciesSecondary = pageBinding.cbSpeciesShowSecondary.isChecked
            showSpeciesRate = pageBinding.cbSpeciesShowRate.isChecked
            showSpeciesTrend = pageBinding.cbSpeciesShowTrend.isChecked
            updateSpeciesChartVisibility(pageBinding)
            refreshSpeciesChartData()
        }
        pageBinding.cbSpeciesShowAantallen.setOnClickListener(checkboxListener)
        pageBinding.cbSpeciesShowSecondary.setOnClickListener(checkboxListener)
        pageBinding.cbSpeciesShowRate.setOnClickListener(checkboxListener)
        pageBinding.cbSpeciesShowTrend.setOnClickListener(checkboxListener)

        updateSpeciesSeasonPills(pageBinding)
        updateSpeciesOptionPills(pageBinding)
        updateSpeciesChartVisibility(pageBinding)
    }

    private fun updateSpeciesSeasonPills(pageBinding: PageDbChartSpeciesBinding) {
        val whiteColor = ContextCompat.getColor(this, R.color.vt5_white)
        val subtitleColor = ContextCompat.getColor(this, R.color.vt5_glass_subtitle_text)
        listOf(
            pageBinding.btnSeasonYear to SpeciesSeason.YEAR,
            pageBinding.btnSeasonSpring to SpeciesSeason.SPRING,
            pageBinding.btnSeasonAutumn to SpeciesSeason.AUTUMN,
        ).forEach { (btn, season) ->
            val active = selectedSpeciesSeason == season
            btn.setBackgroundResource(
                if (active) R.drawable.bg_vt5_glass_chip_active else R.drawable.bg_vt5_glass_chip_inactive,
            )
            btn.setTextColor(if (active) whiteColor else subtitleColor)
        }
    }

    private fun updateSpeciesOptionPills(pageBinding: PageDbChartSpeciesBinding) {
        val whiteColor = ContextCompat.getColor(this, R.color.vt5_white)
        val subtitleColor = ContextCompat.getColor(this, R.color.vt5_glass_subtitle_text)

        pageBinding.btnSpeciesToggleTrefkans.setBackgroundResource(
            if (speciesShowTrefkans) R.drawable.bg_vt5_glass_chip_active else R.drawable.bg_vt5_glass_chip_inactive,
        )
        pageBinding.btnSpeciesToggleTrefkans.setTextColor(if (speciesShowTrefkans) whiteColor else subtitleColor)

        pageBinding.btnSpeciesToggleEffortFilter.setBackgroundResource(
            if (speciesFilterMinEffort) R.drawable.bg_vt5_glass_chip_active else R.drawable.bg_vt5_glass_chip_inactive,
        )
        pageBinding.btnSpeciesToggleEffortFilter.setTextColor(if (speciesFilterMinEffort) whiteColor else subtitleColor)
    }

    private fun updateSpeciesChartVisibility(pageBinding: PageDbChartSpeciesBinding) {
        val showBottom = showSpeciesRate || showSpeciesTrend
        val showTop = showSpeciesBirds || showSpeciesSecondary || !showBottom
        pageBinding.chartSpeciesTop.isVisible = showTop
        pageBinding.chartSpeciesRate.isVisible = showBottom
        pageBinding.spacerSpeciesCharts.isVisible = showTop && showBottom
        pageBinding.cbSpeciesShowSecondary.setText(
            if (speciesShowTrefkans) R.string.db_beheer_tab_trefkans else R.string.db_beheer_tab_sessions,
        )
    }

    private fun loadSpeciesForFilter() {
        val selectedSiteId = availableSiteIds.getOrNull(binding.spinnerSiteFilter.selectedItemPosition)
        speciesListJob?.cancel()
        speciesListJob = lifecycleScope.launch {
            try {
                val loaded = withContext(Dispatchers.IO) {
                    val dao = database.tellingDao()
                    val summaryRows = dao.getSpeciesSummaryForSite(selectedSiteId)
                    val snapshot = runCatching { ServerDataCache.getOrLoad(applicationContext) }.getOrNull()
                    val namesMap = snapshot?.speciesById.orEmpty()
                    val locale = Locale.getDefault()

                    val options = summaryRows.map { row ->
                        val name = namesMap[row.soortid]?.soortnaam
                            ?.takeIf { it.isNotBlank() }
                            ?: row.soortid
                        SpeciesFilterOption(soortId = row.soortid, name = name)
                    }
                    val sorted = options.sortedBy { it.name.lowercase(locale) }
                    val topOption = options.firstOrNull()
                    sorted to topOption
                }

                availableSpecies = loaded.first
                val currentSelection = selectedSpeciesId?.let { currentId ->
                    availableSpecies.firstOrNull { it.soortId == currentId }
                }
                val effectiveOption = currentSelection ?: loaded.second
                selectedSpeciesId = effectiveOption?.soortId
                selectedSpeciesName = effectiveOption?.name.orEmpty()

                chartPagerAdapter.speciesBinding?.let { bindSpeciesDropdown(it) }
                refreshSpeciesChartData()
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                ErrorLogger.logError(
                    context = applicationContext,
                    tag = TAG,
                    message = "Fout bij laden van soortenlijst voor soort-evolutiegrafiek",
                    throwable = e,
                )
            }
        }
    }

    private fun bindSpeciesDropdown(pageBinding: PageDbChartSpeciesBinding) {
        val labels = availableSpecies.map { it.name }
        val adapter = ArrayAdapter(this, R.layout.item_vt5_glass_dropdown, labels)
        pageBinding.acSpeciesSelector.setDropDownBackgroundResource(R.drawable.bg_vt5_glass_dropdown)
        pageBinding.acSpeciesSelector.setAdapter(adapter)
        pageBinding.acSpeciesSelector.setText(selectedSpeciesName, false)
        pageBinding.acSpeciesSelector.setOnItemClickListener { _, _, position, _ ->
            val pickedName = adapter.getItem(position).orEmpty()
            val option = availableSpecies.firstOrNull { it.name == pickedName } ?: return@setOnItemClickListener
            selectedSpeciesId = option.soortId
            selectedSpeciesName = option.name
            val imm = getSystemService(INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(pageBinding.acSpeciesSelector.windowToken, 0)
            pageBinding.acSpeciesSelector.clearFocus()
            refreshSpeciesChartData()
        }
    }

    private fun refreshSpeciesChartData() {
        val speciesId = selectedSpeciesId
        val selectedSiteId = availableSiteIds.getOrNull(binding.spinnerSiteFilter.selectedItemPosition)
        val season = selectedSpeciesSeason
        val filterMinEffort = speciesFilterMinEffort
        val useTrefkans = speciesShowTrefkans
        val showBirds = showSpeciesBirds
        val showSecondary = showSpeciesSecondary
        val showRate = showSpeciesRate
        val showTrend = showSpeciesTrend

        speciesChartJob?.cancel()
        if (speciesId.isNullOrBlank()) {
            chartPagerAdapter.speciesBinding?.let { clearSpeciesUi(it) }
            return
        }

        speciesChartJob = lifecycleScope.launch {
            try {
                val summary = withContext(Dispatchers.IO) {
                    val dao = database.tellingDao()
                    val allSessionRows = dao.getSessionAndEffortByYearAndSeason(
                        siteId = selectedSiteId,
                        minMonth = season.minMonth,
                        maxMonth = season.maxMonth,
                    )
                    val allSpeciesRows = dao.getSpeciesStatsByYearAndSeason(
                        speciesId = speciesId,
                        siteId = selectedSiteId,
                        minMonth = season.minMonth,
                        maxMonth = season.maxMonth,
                    )
                    val sessionRows = if (selectedRelevantYears == null) {
                        allSessionRows
                    } else {
                        allSessionRows.filter { it.year in selectedRelevantYears!! }
                    }
                    val speciesRows = if (selectedRelevantYears == null) {
                        allSpeciesRows
                    } else {
                        allSpeciesRows.filter { it.year in selectedRelevantYears!! }
                    }

                    withContext(Dispatchers.Default) {
                        DatabaseSpeciesEvolutionCalculator.build(
                            sessionRows = sessionRows,
                            speciesRows = speciesRows,
                            filterMinEffort = filterMinEffort,
                        )
                    }
                }

                val pageBinding = chartPagerAdapter.speciesBinding ?: return@launch
                if (summary == null) {
                    clearSpeciesUi(pageBinding)
                    return@launch
                }

                pageBinding.layoutSpeciesChartsContainer.isVisible = true
                pageBinding.tvSpeciesEmpty.isVisible = false
                updateSpeciesChartVisibility(pageBinding)
                bindSpeciesKpi(pageBinding, summary)
                applySpeciesCharts(pageBinding, summary)

                val years = summary.points.map { it.year }
                val birdValues = summary.points.map { if (showBirds) it.birdCount.toFloat() else 0f }
                val secondaryValues = summary.points.map {
                    if (!showSecondary) {
                        0f
                    } else if (useTrefkans) {
                        it.trefkansPct
                    } else {
                        it.sessionCount.toFloat()
                    }
                }
                val rateValues = summary.points.map { if (showRate) it.birdsPerHour else 0f }
                val trendValues = summary.points.map { if (showTrend) it.movingAvg5Yr else 0f }

                speciesTopProducer.runTransaction {
                    lineSeries { series(years, birdValues) }
                    lineSeries { series(years, secondaryValues) }
                }
                speciesRateProducer.runTransaction {
                    lineSeries { series(years, rateValues) }
                    lineSeries { series(years, trendValues) }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                ErrorLogger.logError(
                    context = applicationContext,
                    tag = TAG,
                    message = "Fout bij opbouwen soort-evolutiegrafiek",
                    throwable = e,
                )
            }
        }
    }

    private fun clearSpeciesUi(pageBinding: PageDbChartSpeciesBinding) {
        val placeholder = getString(R.string.db_beheer_kpi_placeholder)
        pageBinding.tvSpeciesPeriod.text = placeholder
        pageBinding.tvSpeciesTrend.text = placeholder
        pageBinding.tvSpeciesTrend.setTextColor(ContextCompat.getColor(this, R.color.vt5_glass_cyan_bright))
        pageBinding.tvSpeciesAvgHour.text = placeholder
        pageBinding.tvSpeciesTotals.text = placeholder
        pageBinding.layoutSpeciesChartsContainer.isVisible = false
        pageBinding.tvSpeciesEmpty.isVisible = true
    }

    private fun applySpeciesCharts(
        pageBinding: PageDbChartSpeciesBinding,
        summary: SpeciesEvolutionSummary,
    ) {
        val colorBirds = VicoLineChartHelper.getColorTrek(this)
        val colorSecondary = VicoLineChartHelper.getColorWind(this)
        val colorRate = ContextCompat.getColor(this, R.color.vt5_orange)
        val colorTrend = ContextCompat.getColor(this, R.color.vt5_glass_cyan_bright)
        val thickness = VicoLineChartHelper.getLineThicknessDp(this)
        val yearSpacing = VicoLineChartHelper.computeYearAxisSpacing(summary.spanYears, isTabletLayout)
        val showBottom = showSpeciesRate || showSpeciesTrend

        val birdLayer = VicoLineChartHelper.createToggleableLineLayer(
            color = colorBirds,
            thicknessDp = thickness,
            visible = showSpeciesBirds,
            verticalAxisPosition = Axis.Position.Vertical.Start,
        )
        val secondaryLayer = VicoLineChartHelper.createToggleableLineLayer(
            color = colorSecondary,
            thicknessDp = thickness,
            visible = showSpeciesSecondary,
            verticalAxisPosition = Axis.Position.Vertical.End,
        )

        pageBinding.chartSpeciesTop.chart = CartesianChart(
            layers = arrayOf(birdLayer, secondaryLayer),
            startAxis = VerticalAxis.start(
                label = TextComponent(color = Color.WHITE, textSizeSp = 9f),
                valueFormatter = CartesianValueFormatter { _, value, _ ->
                    DatabaseMultiYearStatsCalculator.formatCompactCount(value)
                },
                itemPlacer = VerticalAxis.ItemPlacer.count(count = { 5 }),
            ),
            endAxis = VerticalAxis.end(
                label = TextComponent(color = Color.WHITE, textSizeSp = 9f),
                valueFormatter = CartesianValueFormatter { _, value, _ ->
                    if (speciesShowTrefkans) {
                        String.format(Locale.getDefault(), "%.0f%%", value)
                    } else {
                        String.format(Locale.getDefault(), "%.0f", value)
                    }
                },
                itemPlacer = VerticalAxis.ItemPlacer.count(count = { 5 }),
            ),
            bottomAxis = if (showBottom) {
                VicoLineChartHelper.createYearTickOnlyAxis(yearSpacing)
            } else {
                VicoLineChartHelper.createYearLabelAxis(
                    spacing = yearSpacing,
                    label = VicoLineChartHelper.whiteAxisLabel,
                )
            },
        )

        val rateLayer = VicoLineChartHelper.createToggleableLineLayer(
            color = colorRate,
            thicknessDp = (thickness + 0.4f).coerceAtLeast(1.6f),
            visible = showSpeciesRate,
            verticalAxisPosition = null,
        )
        val trendLayer = VicoLineChartHelper.createToggleableLineLayer(
            color = colorTrend,
            thicknessDp = (thickness + 0.6f).coerceAtLeast(2.0f),
            visible = showSpeciesTrend,
            verticalAxisPosition = null,
        )
        val rateFormatter = CartesianValueFormatter { _, value, _ ->
            DatabaseSpeciesEvolutionCalculator.formatSpeciesRatePerHour(value)
        }
        val avgDecorations = if (summary.totalEffortHours > 0.0 && summary.avgBirdsPerHour > 0.0) {
            val avgHourText = DatabaseSpeciesEvolutionCalculator.formatSpeciesRatePerHour(summary.avgBirdsPerHour)
            listOf(
                VicoLineChartHelper.createAverageHorizontalLine(
                    averageValue = summary.avgBirdsPerHour,
                    labelText = getString(R.string.db_beheer_multiyear_kpi_avg_hour, avgHourText),
                    lineColor = Color.argb(175, 226, 232, 240),
                    labelColor = Color.rgb(226, 232, 240),
                ),
            )
        } else {
            emptyList()
        }

        pageBinding.chartSpeciesRate.chart = CartesianChart(
            layers = arrayOf(rateLayer, trendLayer),
            startAxis = VerticalAxis.start(
                label = TextComponent(color = Color.WHITE, textSizeSp = 9f),
                valueFormatter = rateFormatter,
                itemPlacer = VerticalAxis.ItemPlacer.count(count = { 5 }),
            ),
            endAxis = VerticalAxis.end(
                label = TextComponent(color = Color.WHITE, textSizeSp = 9f),
                valueFormatter = rateFormatter,
                itemPlacer = VerticalAxis.ItemPlacer.count(count = { 5 }),
            ),
            bottomAxis = VicoLineChartHelper.createYearLabelAxis(
                spacing = yearSpacing,
                label = VicoLineChartHelper.whiteAxisLabel,
            ),
            decorations = avgDecorations,
        )
    }

    private fun bindSpeciesKpi(
        pageBinding: PageDbChartSpeciesBinding,
        summary: SpeciesEvolutionSummary,
    ) {
        pageBinding.tvSpeciesPeriod.text = if (summary.minYear == summary.maxYear) {
            getString(R.string.db_beheer_multiyear_kpi_period_single, summary.minYear)
        } else {
            getString(
                R.string.db_beheer_multiyear_kpi_period,
                summary.minYear,
                summary.maxYear,
                summary.spanYears,
            )
        }

        val trendPct = summary.annualTrendPct
        when {
            trendPct == null -> {
                pageBinding.tvSpeciesTrend.text = getString(R.string.db_beheer_kpi_placeholder)
                pageBinding.tvSpeciesTrend.setTextColor(ContextCompat.getColor(this, R.color.vt5_glass_subtitle_text))
            }
            abs(trendPct) < 0.5 -> {
                pageBinding.tvSpeciesTrend.text = getString(R.string.db_beheer_species_trend_stable)
                pageBinding.tvSpeciesTrend.setTextColor(ContextCompat.getColor(this, R.color.vt5_glass_cyan_bright))
            }
            trendPct > 0.0 -> {
                pageBinding.tvSpeciesTrend.text = getString(R.string.db_beheer_species_trend_up, trendPct)
                pageBinding.tvSpeciesTrend.setTextColor(ContextCompat.getColor(this, R.color.vt5_green))
            }
            else -> {
                pageBinding.tvSpeciesTrend.text = getString(R.string.db_beheer_species_trend_down, trendPct)
                pageBinding.tvSpeciesTrend.setTextColor(ContextCompat.getColor(this, R.color.vt5_red))
            }
        }

        val avgHourText = DatabaseSpeciesEvolutionCalculator.formatSpeciesRatePerHour(summary.avgBirdsPerHour)
        pageBinding.tvSpeciesAvgHour.text = if (summary.totalEffortHours > 0.0) {
            getString(R.string.db_beheer_multiyear_kpi_avg_hour, avgHourText)
        } else {
            getString(R.string.db_beheer_kpi_placeholder)
        }

        val totalBirdsText = DatabaseMultiYearStatsCalculator.formatCompactCount(summary.totalBirds.toDouble())
        val peakYear = summary.peakYear
        pageBinding.tvSpeciesTotals.text = if (peakYear != null && summary.peakBirdsPerHour > 0.0) {
            val peakText = DatabaseSpeciesEvolutionCalculator.formatSpeciesRatePerHour(summary.peakBirdsPerHour)
            getString(
                R.string.db_beheer_species_kpi_totals,
                totalBirdsText,
                peakYear,
                peakText,
                summary.overallTrefkansPct,
            )
        } else {
            getString(
                R.string.db_beheer_species_kpi_totals_simple,
                totalBirdsText,
                summary.overallTrefkansPct,
            )
        }
    }

    private fun refreshWeekChartData() {
        val showBirds = showWeekBirds
        val showSessions = showWeekSessions
        val selectedSiteId = availableSiteIds.getOrNull(binding.spinnerSiteFilter.selectedItemPosition)

        weekChartJob?.cancel()
        weekChartJob = lifecycleScope.launch {
            try {
                val (weekBirdTotals, weekSessionTotals) = withContext(Dispatchers.IO) {
                    val birdTotals = FloatArray(53)
                    val sessionTotals = FloatArray(53)
                    val dao = database.tellingDao()

                    if (showBirds) {
                        val birdRows = if (selectedRelevantYears != null) {
                            dao.getBirdCountsByWeekForYears(selectedSiteId, selectedRelevantYears!!.toList())
                        } else if (selectedSiteId == null) {
                            dao.getBirdCountsByWeekGlobal()
                        } else {
                            dao.getBirdCountsByWeekForSite(selectedSiteId)
                        }
                        birdRows.forEach { row ->
                            if (row.week in 1..52) {
                                birdTotals[row.week] = row.count.toFloat()
                            }
                        }
                    }

                    if (showSessions) {
                        val sessionRows = if (selectedRelevantYears != null) {
                            dao.getSessionCountsByWeekForYears(selectedSiteId, selectedRelevantYears!!.toList())
                        } else if (selectedSiteId == null) {
                            dao.getSessionCountsByWeekGlobal()
                        } else {
                            dao.getSessionCountsByWeekForSite(selectedSiteId)
                        }
                        sessionRows.forEach { row ->
                            if (row.week in 1..52) {
                                sessionTotals[row.week] = row.count.toFloat()
                            }
                        }
                    }

                    birdTotals to sessionTotals
                }

                weekModelProducer.runTransaction {
                    lineSeries { series(weekBirdTotals.toList()) }
                    lineSeries { series(weekSessionTotals.toList()) }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                ErrorLogger.logError(
                    context = applicationContext,
                    tag = TAG,
                    message = "Fout bij opbouwen weekgrafiekdata",
                    throwable = e,
                )
            }
        }
    }

    private fun refreshMultiYearChartData() {
        val showBirds = showYearBirds
        val showSessions = showYearSessions
        val showRate = showYearBirdsPerHour
        val selectedSiteId = availableSiteIds.getOrNull(binding.spinnerSiteFilter.selectedItemPosition)

        multiYearChartJob?.cancel()
        multiYearChartJob = lifecycleScope.launch {
            try {
                val summary = withContext(Dispatchers.IO) {
                    val dao = database.tellingDao()
                    val allSessionRows = dao.getSessionAndEffortByYear(selectedSiteId)
                    val allBirdRows = dao.getBirdCountsByYear(selectedSiteId)
                    val sessionRows = if (selectedRelevantYears == null) allSessionRows else allSessionRows.filter { it.year in selectedRelevantYears!! }
                    val birdRows = if (selectedRelevantYears == null) allBirdRows else allBirdRows.filter { it.year in selectedRelevantYears!! }

                    withContext(Dispatchers.Default) {
                        DatabaseMultiYearStatsCalculator.build(sessionRows, birdRows)
                    }
                }

                val pageBinding = chartPagerAdapter.multiYearBinding ?: return@launch
                if (summary == null) {
                    val placeholder = getString(R.string.db_beheer_kpi_placeholder)
                    pageBinding.tvMultiYearPeriod.text = placeholder
                    pageBinding.tvMultiYearAvgYear.text = placeholder
                    pageBinding.tvMultiYearAvgHour.text = placeholder
                    pageBinding.tvMultiYearTotals.text = placeholder
                    pageBinding.layoutMultiYearChartsContainer.isVisible = false
                    pageBinding.tvMultiYearEmpty.isVisible = true
                    return@launch
                }

                pageBinding.layoutMultiYearChartsContainer.isVisible = true
                pageBinding.tvMultiYearEmpty.isVisible = false
                updateMultiYearChartVisibility(pageBinding)
                bindMultiYearKpi(pageBinding, summary)
                applyMultiYearCharts(pageBinding, summary)

                val years = summary.points.map { it.year }
                val birdValues = summary.points.map { if (showBirds) it.birdCount.toFloat() else 0f }
                val sessionValues = summary.points.map { if (showSessions) it.sessionCount.toFloat() else 0f }
                val rateValues = summary.points.map { if (showRate) it.birdsPerHour else 0f }

                multiYearTopProducer.runTransaction {
                    lineSeries { series(years, birdValues) }
                    lineSeries { series(years, sessionValues) }
                }
                multiYearRateProducer.runTransaction {
                    lineSeries { series(years, rateValues) }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                ErrorLogger.logError(
                    context = applicationContext,
                    tag = TAG,
                    message = "Fout bij opbouwen meerjarengrafiekdata",
                    throwable = e,
                )
            }
        }
    }

    private fun bindMultiYearKpi(
        pageBinding: PageDbChartMultiYearBinding,
        summary: MultiYearSummary,
    ) {
        pageBinding.tvMultiYearPeriod.text = if (summary.minYear == summary.maxYear) {
            getString(R.string.db_beheer_multiyear_kpi_period_single, summary.minYear)
        } else {
            getString(
                R.string.db_beheer_multiyear_kpi_period,
                summary.minYear,
                summary.maxYear,
                summary.spanYears,
            )
        }

        val avgYearText = DatabaseMultiYearStatsCalculator.formatCompactCount(summary.avgBirdsPerActiveYear)
        pageBinding.tvMultiYearAvgYear.text = getString(R.string.db_beheer_multiyear_kpi_avg_year, avgYearText)

        val avgHourText = DatabaseMultiYearStatsCalculator.formatRatePerHour(summary.avgBirdsPerHour)
        pageBinding.tvMultiYearAvgHour.text = if (summary.totalEffortHours > 0.0) {
            getString(R.string.db_beheer_multiyear_kpi_avg_hour, avgHourText)
        } else {
            getString(R.string.db_beheer_kpi_placeholder)
        }

        val totalBirdsText = DatabaseMultiYearStatsCalculator.formatCompactCount(summary.totalBirds.toDouble())
        pageBinding.tvMultiYearTotals.text = if (summary.peakBirdsPerHour > 0.0) {
            val peakText = DatabaseMultiYearStatsCalculator.formatRatePerHour(summary.peakBirdsPerHour)
            getString(
                R.string.db_beheer_multiyear_kpi_totals,
                totalBirdsText,
                summary.totalSessions,
                peakText,
            )
        } else {
            getString(
                R.string.db_beheer_multiyear_kpi_totals_no_effort,
                totalBirdsText,
                summary.totalSessions,
            )
        }
    }

    private fun scanAndRecoverBackups() {
        if (isBusy) return
        setBusy(busy = true, message = getString(R.string.db_beheer_scanning_backups))
        lifecycleScope.launch {
            try {
                val report = withContext(Dispatchers.IO) {
                    TellingRecoveryManager(applicationContext)
                        .scanAndRecoverAllUnfinishedSessions()
                }
                fileLogger.log(
                    "DatabaseBeheerScherm herstelscan: sessies=${report.sessionsHealed}, " +
                        "records=${report.recordsRecovered}, bestanden=${report.scannedBackupFiles}",
                )
                refreshTableList()
                refreshAllCharts()

                val message = if (report.sessionsHealed > 0 || report.recordsRecovered > 0) {
                    getString(
                        R.string.db_beheer_scan_backups_found,
                        report.sessionsHealed,
                        report.recordsRecovered,
                        report.scannedBackupFiles,
                    )
                } else {
                    getString(R.string.db_beheer_scan_backups_none, report.scannedBackupFiles)
                }
                showGlassAlertDialog(
                    title = getString(R.string.db_beheer_scan_backups_title),
                    message = message,
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                ErrorLogger.logError(
                    context = applicationContext,
                    tag = TAG,
                    message = "Fout tijdens back-up herstelscan",
                    throwable = e,
                )
                showGlassAlertDialog(
                    title = getString(R.string.db_beheer_scan_backups_title),
                    message = getString(R.string.common_error_format, e.message ?: ""),
                )
            } finally {
                setBusy(busy = false)
            }
        }
    }

    private fun startDoubleResetConfirmation(
        targetName: String,
        warningMessage: String,
        onConfirm: () -> Unit,
    ) {
        if (isFinishing || isDestroyed) return
        showGlassAlertDialog(
            title = getString(R.string.db_beheer_clear_target_title, targetName),
            message = warningMessage,
            positiveText = getString(R.string.common_yes).uppercase(Locale.getDefault()),
            showCancel = true,
            onPositive = {
                if (isFinishing || isDestroyed) return@showGlassAlertDialog
                showGlassAlertDialog(
                    title = getString(R.string.db_beheer_confirm_sure_title),
                    message = warningMessage,
                    positiveText = getString(R.string.common_clear).uppercase(Locale.getDefault()),
                    showCancel = true,
                    onPositive = onConfirm,
                )
            },
        )
    }

    private fun performFullDatabaseReset() {
        executeDatabaseReset(
            targetLabel = getString(R.string.db_beheer_full_database_target),
            refreshChart = true,
            clearRoomBlock = {
                val dao = database.tellingDao()
                dao.clearAllHeaders()
                dao.clearAllWaarnemingen()
                dao.clearAllAiLogs()
                dao.clearWeatherArchive()
                dao.clearDailyAnalysis()
                dao.clearPhenologyVault()
                dao.clearSpeciesImages()
                dao.clearSyncLogs()
            },
            afterCommitBlock = {
                AppDataStore.resetTellingId(applicationContext)
                EffortStore.resetAll(applicationContext)
            },
        )
    }

    private fun executeDatabaseReset(
        targetLabel: String,
        refreshChart: Boolean,
        clearRoomBlock: suspend () -> Unit,
        afterCommitBlock: (suspend () -> Unit)? = null,
    ) {
        if (isBusy) return
        setBusy(busy = true, message = getString(R.string.db_beheer_clearing_busy))
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    database.withTransaction {
                        clearRoomBlock()
                    }
                    afterCommitBlock?.invoke()
                }
                fileLogger.log("DatabaseBeheerScherm reset uitgevoerd voor: $targetLabel")
                refreshTableList()
                if (refreshChart) refreshAllCharts()
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                ErrorLogger.logError(
                    context = applicationContext,
                    tag = TAG,
                    message = "Fout bij opschonen van $targetLabel",
                    throwable = e,
                )
                showGlassAlertDialog(
                    title = getString(R.string.db_beheer_clear_target_title, targetLabel),
                    message = getString(R.string.common_error_format, e.message ?: ""),
                )
            } finally {
                setBusy(busy = false)
            }
        }
    }

    private fun refreshTableList() {
        tableRefreshJob?.cancel()
        tableRefreshJob = lifecycleScope.launch {
            try {
                val counts = withContext(Dispatchers.IO) {
                    val dao = database.tellingDao()
                    TableCounts(
                        headers = dao.countHeaders(),
                        waarnemingen = dao.countWaarnemingen(),
                        aiLogs = dao.countAiLogs(),
                        weather = dao.countWeatherArchive(),
                        vault = dao.countPhenologyVault(),
                        dailyReports = dao.countDailyAnalysis(),
                        images = dao.countSpeciesImages(),
                        syncLogs = dao.countSyncLogs(),
                    )
                }

                val dao = database.tellingDao()
                binding.containerTabellen.removeAllViews()

                val sessionsLabel = getString(R.string.db_beheer_table_sessions)
                addTableCard(
                    name = sessionsLabel,
                    count = counts.headers,
                    warningMessage = getString(R.string.db_beheer_clear_sessions_cascade_msg),
                ) {
                    executeDatabaseReset(
                        targetLabel = sessionsLabel,
                        refreshChart = true,
                        clearRoomBlock = { dao.clearAllHeaders() },
                        afterCommitBlock = {
                            AppDataStore.resetTellingId(applicationContext)
                            EffortStore.resetAll(applicationContext)
                        },
                    )
                }

                val obsLabel = getString(R.string.db_beheer_table_observations)
                addTableCard(obsLabel, counts.waarnemingen) {
                    executeDatabaseReset(
                        targetLabel = obsLabel,
                        refreshChart = true,
                        clearRoomBlock = { dao.clearAllWaarnemingen() },
                    )
                }

                val vaultLabel = getString(R.string.db_beheer_table_bsi_vault)
                addTableCard(vaultLabel, counts.vault) {
                    executeDatabaseReset(
                        targetLabel = vaultLabel,
                        refreshChart = false,
                        clearRoomBlock = { dao.clearPhenologyVault() },
                    )
                }

                val dailyLabel = getString(R.string.db_beheer_table_daily_reports)
                addTableCard(dailyLabel, counts.dailyReports) {
                    executeDatabaseReset(
                        targetLabel = dailyLabel,
                        refreshChart = false,
                        clearRoomBlock = { dao.clearDailyAnalysis() },
                    )
                }

                val aiLabel = getString(R.string.db_beheer_table_ai_logs)
                addTableCard(aiLabel, counts.aiLogs) {
                    executeDatabaseReset(
                        targetLabel = aiLabel,
                        refreshChart = false,
                        clearRoomBlock = { dao.clearAllAiLogs() },
                    )
                }

                val weatherLabel = getString(R.string.db_beheer_table_weather)
                addTableCard(weatherLabel, counts.weather) {
                    executeDatabaseReset(
                        targetLabel = weatherLabel,
                        refreshChart = false,
                        clearRoomBlock = { dao.clearWeatherArchive() },
                    )
                }

                val imagesLabel = getString(R.string.db_beheer_table_bird_images)
                addTableCard(imagesLabel, counts.images) {
                    executeDatabaseReset(
                        targetLabel = imagesLabel,
                        refreshChart = false,
                        clearRoomBlock = { dao.clearSpeciesImages() },
                    )
                }

                val syncLabel = getString(R.string.db_beheer_table_sync_logs)
                addTableCard(syncLabel, counts.syncLogs) {
                    executeDatabaseReset(
                        targetLabel = syncLabel,
                        refreshChart = false,
                        clearRoomBlock = { dao.clearSyncLogs() },
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                ErrorLogger.logError(
                    context = applicationContext,
                    tag = TAG,
                    message = "Fout bij verversen tabeloverzicht",
                    throwable = e,
                )
            }
        }
    }

    private fun addTableCard(
        name: String,
        count: Int,
        warningMessage: String = getString(R.string.db_beheer_clear_table_msg, name),
        onReset: () -> Unit,
    ) {
        val itemBinding = ItemDbTabelBinding.inflate(
            LayoutInflater.from(this),
            binding.containerTabellen,
            false,
        )
        itemBinding.tvTabelNaam.text = name
        itemBinding.tvRecordsCount.text = getString(R.string.db_beheer_records_short, count)
        itemBinding.btnWissenRecords.setOnClickListener {
            if (!isBusy) {
                startDoubleResetConfirmation(name, warningMessage, onReset)
            }
        }
        itemBinding.btnWissenTabel.visibility = View.GONE
        binding.containerTabellen.addView(itemBinding.root)
    }

    private fun setBusy(busy: Boolean, message: String? = null) {
        isBusy = busy
        binding.btnScanBackups.isEnabled = !busy
        binding.btnResetDatabase.isEnabled = !busy
        binding.btnTellingenLijst.isEnabled = !busy
        if (busy) {
            if (!isFinishing && !isDestroyed) {
                val dlg = activeProgressDialog
                if (dlg != null && dlg.isShowing && !message.isNullOrBlank()) {
                    ProgressDialogHelper.updateMessage(dlg, message)
                } else {
                    ProgressDialogHelper.dismissSafely(dlg)
                    activeProgressDialog = ProgressDialogHelper.show(
                        this,
                        message ?: getString(R.string.db_beheer_clearing_busy),
                    )
                }
            }
        } else {
            ProgressDialogHelper.dismissSafely(activeProgressDialog)
            activeProgressDialog = null
        }
    }

    private fun showGlassAlertDialog(
        title: String,
        message: String,
        positiveText: String = getString(android.R.string.ok),
        showCancel: Boolean = false,
        onPositive: (() -> Unit)? = null,
    ) {
        if (isFinishing || isDestroyed) return
        val builder = AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(positiveText) { _, _ -> onPositive?.invoke() }
        if (showCancel) {
            builder.setNegativeButton(android.R.string.cancel, null)
        }
        val dialog = builder.create()
        dialog.show()
        DialogStyler.apply(dialog)
    }

    private data class SpeciesFilterOption(
        val soortId: String,
        val name: String,
    )

    private data class TableCounts(
        val headers: Int,
        val waarnemingen: Int,
        val aiLogs: Int,
        val weather: Int,
        val vault: Int,
        val dailyReports: Int,
        val images: Int,
        val syncLogs: Int,
    )

    private data class YearFilterOption(
        val year: Int,
        val countingDays: Long,
        val sessionCount: Long,
        val effortSeconds: Long,
    )

    private var relevantYearOptions: List<YearFilterOption> = emptyList()
    private var selectedRelevantYears: Set<Int>? = null
    private var draftRelevantYears: Set<Int> = emptySet()

    private fun setupYearFilter() {
        binding.panelYearFilter.rvYearTiles.layoutManager = GridLayoutManager(
            this,
            if (isTabletLayout) 3 else 2,
        )
        binding.panelYearFilter.rvYearTiles.adapter = YearTileAdapter()

        binding.btnYearFilter.setOnClickListener {
            draftRelevantYears = selectedRelevantYears
                ?: relevantYearOptions.map { it.year }.toSet()
            updateYearFilterPanel()
            binding.panelYearFilter.root.isVisible = true
        }
        binding.panelYearFilter.btnYearFilterCancel.setOnClickListener {
            binding.panelYearFilter.root.isVisible = false
        }
        binding.panelYearFilter.btnYearFilterApply.setOnClickListener {
            val all = relevantYearOptions.map { it.year }.toSet()
            // null = werkelijk ALLE jaren (geen filter)
            selectedRelevantYears = if (draftRelevantYears.containsAll(all)) null else draftRelevantYears.toSet()
            binding.panelYearFilter.root.isVisible = false
            updateYearFilterPill()
            refreshChartsOnly()
        }
        binding.panelYearFilter.btnYearPresetAll.setOnClickListener {
            draftRelevantYears = relevantYearOptions.map { it.year }.toSet()
            updateYearFilterPanel()
        }
        binding.panelYearFilter.btnYearPresetNone.setOnClickListener {
            draftRelevantYears = emptySet()
            updateYearFilterPanel()
        }
        binding.panelYearFilter.btnYearPresetLast10.setOnClickListener {
            draftRelevantYears = relevantYearOptions
                .sortedByDescending { it.year }
                .take(10)
                .map { it.year }
                .toSet()
            updateYearFilterPanel()
        }
        binding.panelYearFilter.btnYearPresetMinDays.setOnClickListener {
            draftRelevantYears = relevantYearOptions
                .filter { it.countingDays >= 10 }
                .map { it.year }
                .toSet()
            updateYearFilterPanel()
        }
        loadRelevantYears()
    }

    private fun loadRelevantYears(thenRefresh: Boolean = false) {
        lifecycleScope.launch {
            val siteId = availableSiteIds.getOrNull(binding.spinnerSiteFilter.selectedItemPosition)
            val rows = withContext(Dispatchers.IO) {
                database.tellingDao().getSessionAndEffortByYear(siteId)
            }
            relevantYearOptions = rows
                .sortedByDescending { it.year }
                .map {
                    YearFilterOption(
                        year = it.year,
                        countingDays = it.countingDays,
                        sessionCount = it.sessionCount,
                        effortSeconds = it.totalValidEffortSeconds,
                    )
                }

            val available = relevantYearOptions.map { it.year }.toSet()
            selectedRelevantYears = selectedRelevantYears
                ?.intersect(available)
                ?.takeIf { it.isNotEmpty() && it.size < available.size }
            draftRelevantYears = selectedRelevantYears ?: available
            updateYearFilterPill()
            updateYearFilterPanel()
            if (thenRefresh) refreshChartsOnly()
        }
    }

    private fun updateYearFilterPill() {
        val total = relevantYearOptions.size
        val active = selectedRelevantYears?.size ?: total
        binding.btnYearFilter.text = when {
            total == 0 -> getString(R.string.db_beheer_year_filter_all)
            active == 0 -> getString(R.string.db_beheer_year_preset_none)
            active == total -> getString(R.string.db_beheer_year_filter_all)
            else -> getString(R.string.db_beheer_year_filter_partial, active, total)
        }
    }

    private fun updateYearFilterPanel() {
        (binding.panelYearFilter.rvYearTiles.adapter as? YearTileAdapter)?.notifyDataSetChanged()
        val active = draftRelevantYears.size
        val excluded = relevantYearOptions.size - active
        binding.panelYearFilter.tvYearFilterSummary.text = getString(
            R.string.db_beheer_year_summary,
            active,
            relevantYearOptions.size,
            excluded,
        )
        binding.panelYearFilter.tvYearFilterEmpty.isVisible = relevantYearOptions.isEmpty()
        binding.panelYearFilter.rvYearTiles.isVisible = relevantYearOptions.isNotEmpty()

        val activeText = ContextCompat.getColor(this, R.color.vt5_white)
        val inactiveText = ContextCompat.getColor(this, R.color.vt5_glass_subtitle_text)
        binding.panelYearFilter.btnYearPresetAll.setTextColor(
            if (active == relevantYearOptions.size) activeText else inactiveText,
        )
        binding.panelYearFilter.btnYearPresetNone.setTextColor(
            if (active == 0) activeText else inactiveText,
        )
    }

    private inner class YearTileAdapter : RecyclerView.Adapter<YearTileAdapter.YearTileViewHolder>() {
        override fun getItemCount(): Int = relevantYearOptions.size

        override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): YearTileViewHolder {
            val itemBinding = ItemDbYearTileBinding.inflate(
                LayoutInflater.from(parent.context),
                parent,
                false,
            )
            return YearTileViewHolder(itemBinding)
        }

        override fun onBindViewHolder(holder: YearTileViewHolder, position: Int) {
            val option = relevantYearOptions[position]
            val selected = option.year in draftRelevantYears
            holder.binding.tvYear.text = option.year.toString()
            holder.binding.tvYearDays.text = getString(
                R.string.db_beheer_year_tile_days,
                option.countingDays.toInt(),
                option.sessionCount.toInt(),
            )
            holder.binding.tvYearHours.text = getString(
                R.string.db_beheer_year_tile_hours,
                option.effortSeconds / 3600.0,
            )
            holder.binding.tvYearCheck.text = if (selected) "✓" else ""
            holder.binding.tvYearCheck.setBackgroundResource(
                if (selected) R.drawable.bg_vt5_check_checked else R.drawable.bg_vt5_check_unchecked,
            )
            holder.binding.cardYear.setOnClickListener {
                draftRelevantYears = if (option.year in draftRelevantYears) {
                    draftRelevantYears - option.year
                } else {
                    draftRelevantYears + option.year
                }
                updateYearFilterPanel()
            }
        }

        inner class YearTileViewHolder(val binding: ItemDbYearTileBinding) :
            RecyclerView.ViewHolder(binding.root)
    }
}
