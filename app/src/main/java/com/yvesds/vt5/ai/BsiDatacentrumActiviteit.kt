package com.yvesds.vt5.ai

import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.yvesds.vt5.R
import com.yvesds.vt5.core.database.VoiceTallyDatabase
import com.yvesds.vt5.core.database.batch.ExcelImportManager
import com.yvesds.vt5.core.database.weather.WeatherEnrichmentManager
import com.yvesds.vt5.core.opslag.SaFStorageHelper
import com.yvesds.vt5.core.ui.ProgressDialogHelper
import com.yvesds.vt5.features.export.ui.TrektellenExportTestActiviteit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import android.net.Uri
import com.yvesds.vt5.features.export.TrektellenExcelDownloader
import com.yvesds.vt5.features.serverdata.model.ServerDataCache
import org.json.JSONObject
import java.util.Calendar
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class BsiDatacentrumActiviteit : AppCompatActivity() {

    private lateinit var tvBsiStatus: TextView
    private lateinit var tvDbStats: TextView
    private lateinit var btnTerug: MaterialButton
    private lateinit var btnStartAutoPipeline: MaterialButton

    private lateinit var btnStep1Export: MaterialButton
    private lateinit var btnStep2Import: MaterialButton
    private lateinit var btnStep3Weather: MaterialButton
    private lateinit var btnStep4Train: MaterialButton

    private lateinit var btnAiForecast3Days: MaterialButton
    private lateinit var btnKrentenMonitor: MaterialButton
    private lateinit var btnAiDailyReports: MaterialButton

    private lateinit var safStorageHelper: SaFStorageHelper

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.scherm_bsi_datacentrum)

        lifecycleScope.launch {
            if (!com.yvesds.vt5.core.opslag.AppDataStore.isAiEnabled(this@BsiDatacentrumActiviteit)) {
                android.widget.Toast.makeText(this@BsiDatacentrumActiviteit, getString(R.string.bsi_disabled_toast), android.widget.Toast.LENGTH_SHORT).show()
                finish()
            }
        }

        safStorageHelper = SaFStorageHelper(this)

        // Bind UI Elementen
        btnTerug = findViewById(R.id.btnTerug)
        tvBsiStatus = findViewById(R.id.tvBsiStatus)
        tvDbStats = findViewById(R.id.tvDbStats)
        btnStartAutoPipeline = findViewById(R.id.btnStartAutoPipeline)

        btnStep1Export = findViewById(R.id.btnStep1Export)
        btnStep2Import = findViewById(R.id.btnStep2Import)
        btnStep3Weather = findViewById(R.id.btnStep3Weather)
        btnStep4Train = findViewById(R.id.btnStep4Train)

        btnAiForecast3Days = findViewById(R.id.btnAiForecast3Days)
        btnKrentenMonitor = findViewById(R.id.btnKrentenMonitor)
        btnAiDailyReports = findViewById(R.id.btnAiDailyReports)

        // TERUG KNOP
        btnTerug.setOnClickListener {
            finish()
        }

        // INDIVIDUELE STAP KNOPPEN & INFO-SCHERMEN
        btnStep1Export.setOnClickListener {
            startActivity(Intent(this, TrektellenExportTestActiviteit::class.java))
        }

        findViewById<android.widget.ImageView>(R.id.btnInfoStep1)?.setOnClickListener {
            com.yvesds.vt5.core.ui.FloatingInfoDialog.show(
                context = this,
                title = getString(R.string.bsi_step1_title),
                bodyText = getString(R.string.bsi_dc_info_step1_body),
                iconResId = R.drawable.ic_info_circle_exclamation,
                closeButtonText = getString(R.string.sluiten)
            )
        }

        btnStep2Import.setOnClickListener {
            runExcelBatchImport()
        }

        findViewById<android.widget.ImageView>(R.id.btnInfoStep2)?.setOnClickListener {
            com.yvesds.vt5.core.ui.FloatingInfoDialog.show(
                context = this,
                title = getString(R.string.bsi_step2_title),
                bodyText = getString(R.string.bsi_dc_info_step2_body),
                iconResId = R.drawable.ic_info_circle_exclamation,
                closeButtonText = getString(R.string.sluiten)
            )
        }

        btnStep3Weather.setOnClickListener {
            runWeatherEnrichment()
        }

        findViewById<android.widget.ImageView>(R.id.btnInfoStep3)?.setOnClickListener {
            com.yvesds.vt5.core.ui.FloatingInfoDialog.show(
                context = this,
                title = getString(R.string.bsi_dc_info_step3_title),
                bodyText = getString(R.string.bsi_dc_info_step3_body),
                iconResId = R.drawable.ic_info_circle_exclamation,
                closeButtonText = getString(R.string.sluiten)
            )
        }

        btnStep4Train.setOnClickListener {
            runAiTrainingFlow()
        }

        findViewById<android.widget.ImageView>(R.id.btnInfoStep4)?.setOnClickListener {
            com.yvesds.vt5.core.ui.FloatingInfoDialog.show(
                context = this,
                title = getString(R.string.bsi_step4_title),
                bodyText = getString(R.string.bsi_dc_info_step4_body),
                iconResId = R.drawable.ic_info_circle_exclamation,
                closeButtonText = getString(R.string.sluiten)
            )
        }

        // AUTOMATISCHE 1-KLIK BSI PIJPLIJN
        btnStartAutoPipeline.setOnClickListener {
            runAutomatedBsiPipeline()
        }

        // RESULTATEN & AI OUTPUT KNOPPEN
        // RESULTATEN & AI OUTPUT KNOPPEN & OPKLAPBAAR MENU
        val layoutHeaderResults = findViewById<android.view.View>(R.id.layoutHeaderResults)
        val layoutResultsContent = findViewById<android.view.View>(R.id.layoutResultsContent)
        val tvArrowResults = findViewById<TextView>(R.id.tvArrowResults)

        layoutHeaderResults?.setOnClickListener {
            val isVisible = layoutResultsContent?.visibility == android.view.View.VISIBLE
            layoutResultsContent?.visibility = if (isVisible) android.view.View.GONE else android.view.View.VISIBLE
            tvArrowResults?.text = if (isVisible) "▼" else "▲"
        }

        btnAiForecast3Days.setOnClickListener {
            startActivity(Intent(this, AiForecastScherm::class.java))
        }

        findViewById<android.widget.ImageView>(R.id.btnInfoForecast)?.setOnClickListener {
            com.yvesds.vt5.core.ui.FloatingInfoDialog.show(
                context = this,
                title = getString(R.string.bsi_dc_module_forecast),
                bodyText = getString(R.string.bsi_dc_info_forecast_body),
                iconResId = R.drawable.ic_info_circle_exclamation,
                closeButtonText = getString(R.string.sluiten)
            )
        }

        btnKrentenMonitor.setOnClickListener {
            startActivity(Intent(this, KrentenMonitorActiviteit::class.java))
        }

        findViewById<android.widget.ImageView>(R.id.btnInfoKrenten)?.setOnClickListener {
            com.yvesds.vt5.core.ui.FloatingInfoDialog.show(
                context = this,
                title = getString(R.string.bsi_dc_module_krenten),
                bodyText = getString(R.string.bsi_dc_info_krenten_body),
                iconResId = R.drawable.ic_info_circle_exclamation,
                closeButtonText = getString(R.string.sluiten)
            )
        }

        btnAiDailyReports.setOnClickListener {
            startActivity(Intent(this, AiReportListActiviteit::class.java))
        }

        findViewById<android.widget.ImageView>(R.id.btnInfoDailyReports)?.setOnClickListener {
            com.yvesds.vt5.core.ui.FloatingInfoDialog.show(
                context = this,
                title = getString(R.string.bsi_dc_module_reports),
                bodyText = getString(R.string.bsi_dc_info_reports_body),
                iconResId = R.drawable.ic_info_circle_exclamation,
                closeButtonText = getString(R.string.sluiten)
            )
        }

        findViewById<MaterialButton>(R.id.btnSoortAnalyse)?.setOnClickListener {
            startActivity(Intent(this, com.yvesds.vt5.core.database.ui.DatabaseSoortOverzichtActiviteit::class.java))
        }

        findViewById<android.widget.ImageView>(R.id.btnInfoSoortAnalyse)?.setOnClickListener {
            com.yvesds.vt5.core.ui.FloatingInfoDialog.show(
                context = this,
                title = getString(R.string.bsi_dc_module_species),
                bodyText = getString(R.string.bsi_dc_info_species_body),
                iconResId = R.drawable.ic_info_circle_exclamation,
                closeButtonText = getString(R.string.sluiten)
            )
        }

        findViewById<MaterialButton>(R.id.btnAiEvaluation)?.setOnClickListener {
            startActivity(Intent(this, AiLogActiviteit::class.java))
        }

        findViewById<android.widget.ImageView>(R.id.btnInfoAiEvaluation)?.setOnClickListener {
            com.yvesds.vt5.core.ui.FloatingInfoDialog.show(
                context = this,
                title = getString(R.string.bsi_dc_module_logs),
                bodyText = getString(R.string.bsi_dc_info_logs_body),
                iconResId = R.drawable.ic_info_circle_exclamation,
                closeButtonText = getString(R.string.sluiten)
            )
        }

        // Update BSI status en tellingen
        updateBsiStatus()
    }

    override fun onResume() {
        super.onResume()
        updateBsiStatus()
    }

    /**
     * Controleert de status van de Room DB en BSI AI-bestanden om de live statusbalk (🔴/🟡/🟢) in te stellen.
     */
    private fun updateBsiStatus() {
        lifecycleScope.launch(Dispatchers.IO) {
            val db = VoiceTallyDatabase.getDatabase(this@BsiDatacentrumActiviteit)
            val count = db.tellingDao().getAllHeaders().size

            // Controleer of getrainde BSI bestanden aanwezig zijn
            val hasTrainedModel = safStorageHelper.readModelFile("bsi_weights.json") != null ||
                    safStorageHelper.readModelFile("species_weights.json") != null

            withContext(Dispatchers.Main) {
                tvDbStats.text = getString(R.string.bsi_datacentrum_db_count_format, count)

                when {
                    count == 0 -> {
                        tvBsiStatus.text = getString(R.string.bsi_status_red)
                    }
                    !hasTrainedModel -> {
                        tvBsiStatus.text = getString(R.string.bsi_status_orange)
                    }
                    else -> {
                        tvBsiStatus.text = getString(R.string.bsi_status_green)
                    }
                }
            }
        }
    }

    private data class SiteOption(val id: String, val name: String)

    private suspend fun loadImportManifest(): JSONObject {
        return withContext(Dispatchers.IO) {
            try {
                val importsDir = safStorageHelper.getImportsDirSuspend() ?: return@withContext JSONObject()
                val file = importsDir.findFile("bsi_import_history.json") ?: return@withContext JSONObject()
                val content = contentResolver.openInputStream(file.uri)?.use { it.bufferedReader().readText() }
                if (!content.isNullOrBlank()) JSONObject(content) else JSONObject()
            } catch (e: Exception) {
                Log.e("BsiDatacentrum", "Fout bij laden import manifest: ${e.message}")
                JSONObject()
            }
        }
    }

    private suspend fun saveImportManifest(manifest: JSONObject) {
        withContext(Dispatchers.IO) {
            try {
                val vt5Dir = safStorageHelper.getVt5DirIfExistsSuspend() ?: return@withContext
                val importsDir = safStorageHelper.findOrCreateDirectorySuspend(vt5Dir, "imports") ?: return@withContext
                val file = importsDir.findFile("bsi_import_history.json")
                    ?: importsDir.createFile("application/json", "bsi_import_history.json")
                    ?: return@withContext
                contentResolver.openOutputStream(file.uri, "wt")?.use { out ->
                    out.write(manifest.toString(2).toByteArray(Charsets.UTF_8))
                }
            } catch (e: Exception) {
                Log.e("BsiDatacentrum", "Fout bij opslaan import manifest: ${e.message}")
            }
        }
    }

    private fun checkHeaderFileHasData(uri: Uri): Boolean {
        return try {
            contentResolver.openInputStream(uri)?.use { inputStream ->
                org.dhatim.fastexcel.reader.ReadableWorkbook(inputStream).use { workbook ->
                    val sheet = workbook.sheets.findFirst().orElse(null) ?: return false
                    sheet.openStream().use { rowStream ->
                        val iterator = rowStream.iterator()
                        if (!iterator.hasNext()) return false // no row 1
                        iterator.next() // skip header row 1
                        if (!iterator.hasNext()) return false // no row 2
                        val row2 = iterator.next()
                        var cellFound = false
                        for (i in 0 until row2.cellCount) {
                            val text = row2.getCellText(i).trim()
                            if (text.isNotEmpty() && text != "null") {
                                cellFound = true
                                break
                            }
                        }
                        cellFound
                    }
                }
            } ?: false
        } catch (e: Exception) {
            Log.e("BsiDatacentrum", "Fout bij inspecteren header bestand: ${e.message}")
            false
        }
    }

    /**
     * Start de Geautomatiseerde BSI Pijplijn met visuele voortgangsindicator en duidelijke keuzes.
     */
    private fun runAutomatedBsiPipeline() {
        lifecycleScope.launch {
            val rawSiteOptions = mutableListOf<SiteOption>()
            try {
                val snapshot = withContext(Dispatchers.IO) { ServerDataCache.getOrLoad(this@BsiDatacentrumActiviteit) }
                val sites = snapshot.sitesById.values.sortedBy { it.telpostnaam.lowercase(Locale.getDefault()) }
                if (sites.isNotEmpty()) {
                    sites.forEach { site ->
                        if (site.telpostid.isNotBlank() && site.telpostnaam.isNotBlank() && site.telpostid != "5177") {
                            rawSiteOptions.add(SiteOption(site.telpostid, site.telpostnaam))
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e("BsiDatacentrum", "Fout bij laden telposten uit ServerDataCache: ${e.message}")
            }

            if (rawSiteOptions.isEmpty()) {
                val db = VoiceTallyDatabase.getDatabase(this@BsiDatacentrumActiviteit)
                val dbSiteIds = withContext(Dispatchers.IO) { db.tellingDao().getUniqueTelpostIds() }
                dbSiteIds.filter { it != "5177" }.forEach { id ->
                    rawSiteOptions.add(SiteOption(id, "Telpost $id"))
                }
            }

            if (rawSiteOptions.isEmpty()) {
                rawSiteOptions.add(SiteOption("4310", "De Horde"))
                rawSiteOptions.add(SiteOption("5719", "Spanjaardduin"))
                rawSiteOptions.add(SiteOption("1", "Fonteintjes"))
            }

            val displayOptions = arrayOf(getString(R.string.bsi_dc_all_sites_option, rawSiteOptions.size)) +
                    rawSiteOptions.map { "📌 ${it.name} (${it.id})" }.toTypedArray()

            AlertDialog.Builder(this@BsiDatacentrumActiviteit)
                .setTitle(getString(R.string.bsi_dc_select_site_pipeline_title))
                .setItems(displayOptions) { _, index ->
                    val chosenSite = if (index == 0) null else rawSiteOptions[index - 1]
                    val targetSiteIds = if (chosenSite == null) rawSiteOptions.map { it.id }.filter { it != "5177" } else listOf(chosenSite.id)
                    val siteNameLabel = chosenSite?.let { "${it.name} (${it.id})" } ?: getString(R.string.bsi_dc_all_sites_label, rawSiteOptions.size)

                    AlertDialog.Builder(this@BsiDatacentrumActiviteit)
                        .setTitle(getString(R.string.bsi_dc_start_pipeline_title))
                        .setMessage(getString(R.string.bsi_dc_start_pipeline_msg, siteNameLabel, Calendar.getInstance().get(Calendar.YEAR)))
                        .setPositiveButton(getString(R.string.bsi_dc_btn_start)) { _, _ ->
                            executeAutomatedPipeline(targetSiteIds, rawSiteOptions.associate { it.id to it.name })
                        }
                        .setNegativeButton(getString(R.string.dlg_cancel), null)
                        .show()
                }
                .setNegativeButton(getString(R.string.dlg_cancel), null)
                .show()
        }
    }

    /**
     * Voert de Pijplijn uit met slimme downloads, rij 2 controle en live voortgangsindicator.
     */
    private fun executeAutomatedPipeline(targetSiteIds: List<String>, siteNamesMap: Map<String, String>) {
        val progressDialog = ProgressDialogHelper.show(
            this,
            getString(R.string.bsi_dc_pipeline_started_progress)
        )

        lifecycleScope.launch {
            val importManager = ExcelImportManager(this@BsiDatacentrumActiviteit)
            val weatherManager = WeatherEnrichmentManager(this@BsiDatacentrumActiviteit)
            val trainer = Trainer(this@BsiDatacentrumActiviteit, ModelStore(this@BsiDatacentrumActiviteit))
            val downloader = TrektellenExcelDownloader(this@BsiDatacentrumActiviteit)

            var importedPairsCount = 0
            var totalDownloadedHeader = 0
            var totalDownloadedData = 0
            var skippedEmptyYears = 0
            var skippedExistingYears = 0

            val currentYear = Calendar.getInstance().get(Calendar.YEAR)
            val manifest = loadImportManifest()
            val filteredTargetSiteIds = targetSiteIds.filter { it != "5177" }

            try {
                for ((siteIndex, siteId) in filteredTargetSiteIds.withIndex()) {
                    val siteName = siteNamesMap[siteId] ?: "Telpost $siteId"

                    for (year in currentYear downTo 1950) {
                        val manifestKey = "${siteId}_$year"

                        // Sla reeds verwerkte historische jaren over (< currentYear)
                        if (year < currentYear && manifest.has(manifestKey)) {
                            val obj = manifest.optJSONObject(manifestKey)
                            if (obj != null && obj.has("hasData")) {
                                val hasData = obj.getBoolean("hasData")
                                if (!hasData) {
                                    skippedEmptyYears++
                                } else {
                                    skippedExistingYears++
                                }
                                continue
                            }
                        }

                        ProgressDialogHelper.updateMessage(
                            progressDialog,
                            "[Stap 1/3] Telpost ${siteIndex + 1}/${targetSiteIds.size}: $siteName\n" +
                            "Controleer jaar $year op Trektellen.nl..."
                        )

                        // 1. Download Header-bestand
                        val headerResult = withContext(Dispatchers.IO) {
                            downloader.downloadSingleExport(
                                telpostNumber = siteId,
                                year = year,
                                exportType = 1,
                                validatePkHeader = true
                            )
                        }

                        if (headerResult.isFailure) {
                            val keyObj = JSONObject().apply {
                                put("hasData", false)
                                put("updated", System.currentTimeMillis())
                                put("reason", "download_failed_or_no_data")
                            }
                            manifest.put(manifestKey, keyObj)
                            saveImportManifest(manifest)
                            skippedEmptyYears++
                            continue
                        }

                        totalDownloadedHeader++
                        val headerFilename = "Trektellen_headerdata_${siteId}_${year}.xlsx"
                        val importsDir = safStorageHelper.getImportsDirSuspend()
                        val headerFile = importsDir?.findFile(headerFilename)

                        if (headerFile == null) {
                            val keyObj = JSONObject().apply {
                                put("hasData", false)
                                put("updated", System.currentTimeMillis())
                            }
                            manifest.put(manifestKey, keyObj)
                            saveImportManifest(manifest)
                            continue
                        }

                        // 2. Inspecteer Rij 2 van Header-bestand
                        val hasDataInRow2 = withContext(Dispatchers.IO) {
                            checkHeaderFileHasData(headerFile.uri)
                        }

                        if (!hasDataInRow2) {
                            Log.i("BsiPipeline", "Rij 2 is leeg voor site $siteId jaar $year. Header verwijderen, data niet downloaden.")
                            withContext(Dispatchers.IO) {
                                try { headerFile.delete() } catch (_: Exception) {}
                            }
                            val keyObj = JSONObject().apply {
                                put("hasData", false)
                                put("updated", System.currentTimeMillis())
                            }
                            manifest.put(manifestKey, keyObj)
                            saveImportManifest(manifest)
                            skippedEmptyYears++
                            continue
                        }

                        // 3. Rij 2 bevat data -> Download Data-bestand
                        ProgressDialogHelper.updateMessage(
                            progressDialog,
                            "[Stap 1/3] Telpost ${siteIndex + 1}/${targetSiteIds.size}: $siteName\n" +
                            "Jaar $year heeft tellingen! Data-bestand ophalen..."
                        )

                        val dataResult = withContext(Dispatchers.IO) {
                            downloader.downloadSingleExport(
                                telpostNumber = siteId,
                                year = year,
                                exportType = 2,
                                validatePkHeader = true
                            )
                        }

                        if (dataResult.isSuccess) {
                            totalDownloadedData++
                            val dataFilename = "Trektellen_data_${siteId}_${year}.xlsx"
                            val dataFile = importsDir.findFile(dataFilename)

                            if (dataFile != null) {
                                ProgressDialogHelper.updateMessage(
                                    progressDialog,
                                    "[Stap 1/3] Importeren in Database:\n$siteName - Jaar $year"
                                )
                                val importedOk = withContext(Dispatchers.IO) {
                                    importManager.importPair(headerFile.uri, dataFile.uri) { msg, c, t ->
                                        Log.d("BsiPipeline", "Import ($c/$t): $msg")
                                    }
                                }
                                if (importedOk) {
                                    importedPairsCount++
                                }
                            }
                        }

                        val keyObj = JSONObject().apply {
                            put("hasData", true)
                            put("updated", System.currentTimeMillis())
                        }
                        manifest.put(manifestKey, keyObj)
                        saveImportManifest(manifest)
                    }
                }

                writeLogToVt5Logs(
                    "PIPELINE_STEP1",
                    "Slimme download & import voltooid.\n" +
                    "Geïmporteerde koppels: $importedPairsCount\n" +
                    "Headers gedownload: $totalDownloadedHeader, Data gedownload: $totalDownloadedData\n" +
                    "Overgeslagen lege jaren: $skippedEmptyYears, Reeds verwerkte historische jaren: $skippedExistingYears"
                )

                // STAP 2: Weerverrijking via Yr.no
                ProgressDialogHelper.updateMessage(
                    progressDialog,
                    "[Stap 2/3] Historische weerdata koppelen via Yr.no..."
                )

                val weatherOk = withContext(Dispatchers.IO) {
                    weatherManager.performEnrichment { msg, curr, total ->
                        lifecycleScope.launch(Dispatchers.Main) {
                            ProgressDialogHelper.updateMessage(
                                progressDialog,
                                "[Stap 2/3] Yr.no Weerdata ($curr/$total):\n$msg"
                            )
                        }
                    }
                }

                writeLogToVt5Logs("PIPELINE_STEP2", "Weerverrijking voltooid: $weatherOk")

                // STAP 3: BSI Model Trainen
                ProgressDialogHelper.updateMessage(
                    progressDialog,
                    "[Stap 3/3] BSI Neuraal Netwerk trainen..."
                )

                withContext(Dispatchers.IO) {
                    trainer.runOnDeviceTraining { msg, curr, total ->
                        lifecycleScope.launch(Dispatchers.Main) {
                            ProgressDialogHelper.updateMessage(
                                progressDialog,
                                "[Stap 3/3] BSI Training ($curr/$total%):\n$msg"
                            )
                        }
                    }
                }

                writeLogToVt5Logs("PIPELINE_STEP3", "BSI Neuraal Netwerk succesvol getraind.")

                updateBsiStatus()

            } catch (e: Exception) {
                Log.e("BsiDatacentrum", "Fout in BSI Pijplijn: ${e.message}", e)
                writeLogToVt5Logs("PIPELINE_ERROR", "Fout in BSI Pijplijn: ${e.message}")
                try {
                    com.yvesds.vt5.core.opslag.ErrorLogger.logError(
                        this@BsiDatacentrumActiviteit,
                        "BsiDatacentrum",
                        "Fout in BSI Pijplijn: ${e.message}",
                        e
                    )
                } catch (_: Exception) {}
            } finally {
                try { progressDialog.dismiss() } catch (_: Exception) {}
            }

            val successMessage = getString(
                R.string.bsi_dc_pipeline_complete_msg,
                importedPairsCount,
                totalDownloadedData,
                skippedEmptyYears,
                skippedExistingYears
            )

            AlertDialog.Builder(this@BsiDatacentrumActiviteit)
                .setTitle(getString(R.string.bsi_dc_pipeline_complete_title))
                .setMessage(successMessage)
                .setPositiveButton(getString(R.string.dlg_ok), null)
                .show()
        }
    }

    private fun runExcelBatchImport() {
        lifecycleScope.launch {
            val importsDir = safStorageHelper.getImportsDirSuspend()
            val files = importsDir?.listFiles() ?: emptyArray()
            val headerFilesAll = files.filter { it.name?.startsWith("Trektellen_headerdata_") == true && it.name?.endsWith(".xlsx") == true }
            val siteIdsInImports = headerFilesAll.mapNotNull { f ->
                val parts = f.name?.split("_") ?: return@mapNotNull null
                if (parts.size >= 3) parts[2] else null
            }.distinct().sorted()

            if (siteIdsInImports.isEmpty()) {
                Toast.makeText(this@BsiDatacentrumActiviteit, getString(R.string.bsi_dc_no_excel_found_toast), Toast.LENGTH_LONG).show()
                return@launch
            }

            val options = arrayOf(getString(R.string.bsi_dc_import_all_sites_option, siteIdsInImports.size)) +
                    siteIdsInImports.map { getString(R.string.bsi_dc_import_single_site_option, it) }.toTypedArray()

            AlertDialog.Builder(this@BsiDatacentrumActiviteit)
                .setTitle(getString(R.string.bsi_dc_select_site_import_title))
                .setItems(options) { _, index ->
                    val chosenSite = if (index == 0) null else siteIdsInImports[index - 1]
                    executeExcelBatchImportForSite(chosenSite)
                }
                .setNegativeButton(getString(R.string.dlg_cancel), null)
                .show()
        }
    }

    private fun executeExcelBatchImportForSite(targetSiteId: String?) {
        val progress = ProgressDialogHelper.show(this, getString(R.string.bsi_dc_batch_import_progress))
        lifecycleScope.launch {
            val importManager = ExcelImportManager(this@BsiDatacentrumActiviteit)
            val importsDir = safStorageHelper.getImportsDirSuspend()
            var count = 0

            if (importsDir != null) {
                val files = importsDir.listFiles()
                val headerFiles = files.filter { file ->
                    val name = file.name ?: ""
                    val isHeader = name.startsWith("Trektellen_headerdata_") && name.endsWith(".xlsx")
                    if (!isHeader) false
                    else if (targetSiteId != null) name.startsWith("Trektellen_headerdata_${targetSiteId}_")
                    else true
                }

                for (headerFile in headerFiles) {
                    val hName = headerFile.name ?: continue
                    val dataName = hName.replace("Trektellen_headerdata_", "Trektellen_data_")
                    val dataFile = files.find { it.name == dataName }

                    if (dataFile != null) {
                        ProgressDialogHelper.updateMessage(progress, getString(R.string.bsi_dc_importing_file_progress, hName))
                        val ok = withContext(Dispatchers.IO) {
                            importManager.importPair(headerFile.uri, dataFile.uri) { msg, _, _ ->
                                Log.d("BsiImport", msg)
                            }
                        }
                        if (ok) count++
                    }
                }
            }

            try { progress.dismiss() } catch (_: Exception) {}
            updateBsiStatus()
            Toast.makeText(this@BsiDatacentrumActiviteit, getString(R.string.bsi_dc_import_complete_toast, count), Toast.LENGTH_LONG).show()
        }
    }

    private fun runWeatherEnrichment() {
        val progress = ProgressDialogHelper.show(this, getString(R.string.bsi_dc_weather_progress))
        lifecycleScope.launch {
            val weatherManager = WeatherEnrichmentManager(this@BsiDatacentrumActiviteit)
            val ok = withContext(Dispatchers.IO) {
                weatherManager.performEnrichment { msg, curr, total ->
                    lifecycleScope.launch(Dispatchers.Main) {
                        ProgressDialogHelper.updateMessage(progress, getString(R.string.bsi_dc_weather_item_progress, curr, total, msg))
                    }
                }
            }
            try { progress.dismiss() } catch (_: Exception) {}
            Toast.makeText(
                this@BsiDatacentrumActiviteit,
                getString(if (ok) R.string.bsi_dc_weather_success_toast else R.string.bsi_dc_weather_done_toast),
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun runAiTrainingFlow() {
        val progress = ProgressDialogHelper.show(this, getString(R.string.bsi_dc_training_starting))
        lifecycleScope.launch {
            val trainer = Trainer(this@BsiDatacentrumActiviteit, ModelStore(this@BsiDatacentrumActiviteit))
            withContext(Dispatchers.IO) {
                trainer.runOnDeviceTraining { msg, curr, total ->
                    lifecycleScope.launch(Dispatchers.Main) {
                        ProgressDialogHelper.updateMessage(progress, getString(R.string.bsi_dc_training_progress, curr, total, msg))
                    }
                }
            }
            try { progress.dismiss() } catch (_: Exception) {}
            updateBsiStatus()
            Toast.makeText(this@BsiDatacentrumActiviteit, getString(R.string.bsi_dc_training_done_toast), Toast.LENGTH_LONG).show()
        }
    }

    private fun writeLogToVt5Logs(eventTag: String, details: String) {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val now = Date()
                val timestampStr = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(now)
                val timeLogStr = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(now)

                val filename = "import_test_log_$timestampStr.txt"
                val logLine = "[$timeLogStr] [$eventTag]\n$details\n----------------------------------------\n"

                val vt5Dir = safStorageHelper.getVt5DirIfExistsSuspend() ?: return@launch
                val logsDir = safStorageHelper.findOrCreateDirectorySuspend(vt5Dir, "logs") ?: return@launch

                val logFile = logsDir.findFile(filename) ?: logsDir.createFile("text/plain", filename)
                if (logFile != null) {
                    contentResolver.openOutputStream(logFile.uri, "wa")?.use { out ->
                        out.write(logLine.toByteArray(Charsets.UTF_8))
                    }
                }
            } catch (e: Exception) {
                Log.e("BsiDatacentrum", "Fout bij schrijven naar Documents/VT5/logs: ${e.message}")
            }
        }
    }
}