@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package com.yvesds.vt5.features.metadata.ui

import android.Manifest
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.util.Log
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.yvesds.vt5.R
import com.yvesds.vt5.core.opslag.AppDataStore
import com.yvesds.vt5.core.opslag.SaFStorageHelper
import com.yvesds.vt5.core.ui.DialogStyler
import com.yvesds.vt5.core.ui.ProgressDialogHelper
import com.yvesds.vt5.databinding.SchermMetadataBinding
import com.yvesds.vt5.features.alias.AliasManager
import com.yvesds.vt5.features.masterClient.MasterClientPrefs
import com.yvesds.vt5.features.masterClient.MasterClientRuntimeStore
import com.yvesds.vt5.features.masterClient.McRuntimePermissions
import com.yvesds.vt5.features.metadata.helpers.MetadataFormManager
import com.yvesds.vt5.features.metadata.helpers.MetadataFormSnapshot
import com.yvesds.vt5.features.metadata.helpers.TellingStarter
import com.yvesds.vt5.features.metadata.helpers.WeatherDataFetcher
import com.yvesds.vt5.features.opstart.usecases.TrektellenAuth
import com.yvesds.vt5.features.recent.RecentSpeciesStore
import com.yvesds.vt5.features.serverdata.model.DataSnapshot
import com.yvesds.vt5.features.serverdata.model.ServerDataCache
import com.yvesds.vt5.features.serverdata.model.ServerDataRepository
import com.yvesds.vt5.features.soort.ui.SoortSelectieScherm
import com.yvesds.vt5.features.telling.TellingSessionManager
import com.yvesds.vt5.utils.SessionRemarksMarker
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Metadata invoerscherm in de VT5 Glassmorphic huisstijl.
 *
 * Delegeert naar:
 * - [MetadataFormManager]: formuliervelden, glas-dropdowns, datum-/tijddialogen en snapshot
 * - [WeatherDataFetcher]: actuele weer-API integratie en statusfeedback
 * - [TellingStarter]: thread-safe start-envelop en Room shadow write
 */
class MetadataScherm : AppCompatActivity() {
    companion object {
        private const val TAG = "MetadataScherm"

        const val EXTRA_VERVOLG_BEGINTIJD_EPOCH = "EXTRA_VERVOLG_BEGINTIJD_EPOCH"
        const val EXTRA_PRESERVE_MASTER_CLIENT_SESSION = "EXTRA_PRESERVE_MASTER_CLIENT_SESSION"
    }

    private lateinit var binding: SchermMetadataBinding
    private var snapshot: DataSnapshot = DataSnapshot()

    private var backgroundLoadJob: Job? = null

    // Guards tegen dubbele netwerk-/start-acties
    private var hasAutoFetchedWeather = false
    private var isWeatherFetching = false
    private var isStartingTelling = false
    private var isAiFetching = false

    private lateinit var saf: SaFStorageHelper

    private lateinit var formManager: MetadataFormManager
    private lateinit var weatherFetcher: WeatherDataFetcher
    private lateinit var tellingStarter: TellingStarter
    private var preserveMasterClientSession = false
    private var preserveMasterClientSessionCommitted = false

    private val requestLocationPerms = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        McRuntimePermissions.cachePermissionResults(this, result)
        val granted = result[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            result[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        if (granted) {
            onWeerAutoClicked()
        } else {
            weatherFetcher.setWeatherErrorState(getString(R.string.meta_weer_status_handmatig))
            Toast.makeText(this, getString(R.string.metadata_error_location_denied), Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = SchermMetadataBinding.inflate(layoutInflater)
        setContentView(binding.root)

        preserveMasterClientSession = intent.getBooleanExtra(EXTRA_PRESERVE_MASTER_CLIENT_SESSION, false) ||
            MasterClientRuntimeStore.hasActiveRuntime()

        // Bij een vervolgtelling moeten bestaande master/client-verbindingen intact blijven.
        // Alleen bij een volledig nieuwe telling-reset zetten we terug naar solo.
        if (!preserveMasterClientSession) {
            MasterClientPrefs.resetToSolo(this)
        }
        TellingSessionManager.clear()

        saf = SaFStorageHelper(this)

        formManager = MetadataFormManager(this, binding, lifecycleScope)
        weatherFetcher = WeatherDataFetcher(this, binding, formManager)
        val prefs = getSharedPreferences("vt5_prefs", MODE_PRIVATE)
        tellingStarter = TellingStarter(this, prefs)

        // Geen keyboard voor datum/tijd
        binding.etDatum.inputType = InputType.TYPE_NULL
        binding.etTijd.inputType = InputType.TYPE_NULL

        // Pickers + defaults
        formManager.initDateTimePickers()
        formManager.prefillCurrentDateTime()
        applySessionRemarksMarker()

        handleVervolgtellingIntent()
        updateSessionBadge()

        // Acties
        binding.btnTerug.setOnClickListener { finish() }
        binding.btnVerder.setOnClickListener { onVerderClicked() }
        binding.btnAnnuleer.setOnClickListener { finish() }
        binding.btnWeerAuto.setOnClickListener { ensureLocationPermissionThenFetch() }
        binding.btnAiCurrentForecast.setOnClickListener { onAiCurrentForecastClicked() }

        lifecycleScope.launch {
            val enabled = AppDataStore.isAiEnabled(this@MetadataScherm)
            binding.btnAiCurrentForecast.visibility = if (enabled) View.VISIBLE else View.GONE
        }

        // Start het laden in stappen (eerste auto-weer fetch gebeurt éénmalig zodra dropdowns klaar zijn)
        loadEssentialData()
    }

    private fun updateSessionBadge() {
        val isVervolg = !intent.getStringExtra(EXTRA_VERVOLG_BEGINTIJD_EPOCH).isNullOrBlank()
        val isMc = MasterClientRuntimeStore.hasActiveRuntime()
        val badgeRes = when {
            isVervolg && isMc -> R.string.meta_badge_vervolg_mc
            isVervolg -> R.string.meta_badge_vervolg
            isMc -> R.string.meta_badge_master_client
            else -> null
        }
        if (badgeRes != null) {
            binding.tvSessionBadge.setText(badgeRes)
            binding.tvSessionBadge.visibility = View.VISIBLE
        } else {
            binding.tvSessionBadge.visibility = View.GONE
        }
    }

    private fun handleVervolgtellingIntent() {
        val vervolgBegintijdEpoch = intent.getStringExtra(EXTRA_VERVOLG_BEGINTIJD_EPOCH)
        if (!vervolgBegintijdEpoch.isNullOrBlank()) {
            try {
                val epochSeconds = vervolgBegintijdEpoch.toLongOrNull()
                if (epochSeconds != null && epochSeconds > 0) {
                    val date = java.util.Date(epochSeconds * 1000L)
                    val dateFmt = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.getDefault())
                    val timeFmt = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
                    binding.etDatum.setText(dateFmt.format(date))
                    binding.etTijd.setText(timeFmt.format(date))

                    formManager.startEpochSec = epochSeconds
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to parse vervolgtelling begintijd: ${e.message}")
            }
        }
        applySessionRemarksMarker()
    }

    private fun applySessionRemarksMarker() {
        val current = binding.etOpmerkingen.text?.toString()
        val updated = SessionRemarksMarker.append(current)
        if (updated != current.orEmpty()) {
            binding.etOpmerkingen.setText(updated)
        }
    }

    private fun loadEssentialData() {
        lifecycleScope.launch {
            try {
                val cachedData = ServerDataCache.getCachedOrNull()
                if (cachedData?.hasMetadataEssentials() == true) {
                    snapshot = cachedData
                    initializeDropdowns()
                    formManager.prefillTellersFromSnapshot(cachedData)
                    triggerInitialWeatherFetchOnce()
                    scheduleBackgroundLoading()
                    return@launch
                }

                val progressDialog = ProgressDialogHelper.show(this@MetadataScherm, getString(R.string.metadata_progress_loading_codes))
                try {
                    val repo = ServerDataRepository(this@MetadataScherm)

                    withContext(Dispatchers.Main) {
                        ProgressDialogHelper.updateMessage(progressDialog, getString(R.string.metadata_progress_loading_sites))
                    }

                    val minimal = repo.loadMinimalData()
                    if (!minimal.hasMetadataEssentials()) {
                        throw IllegalStateException("Telpost- of codedata ontbreken in de lokale serverdata")
                    }
                    snapshot = minimal

                    withContext(Dispatchers.Main) {
                        ProgressDialogHelper.updateMessage(progressDialog, getString(R.string.metadata_progress_preparing_ui))
                        initializeDropdowns()
                        triggerInitialWeatherFetchOnce()
                    }

                    scheduleBackgroundLoading()
                } finally {
                    ProgressDialogHelper.dismissSafely(progressDialog)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error loading essential data: ${e.message}")
                Toast.makeText(this@MetadataScherm, getString(R.string.metadata_error_loading_data), Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun scheduleBackgroundLoading() {
        backgroundLoadJob?.cancel()

        backgroundLoadJob = lifecycleScope.launch {
            try {
                delay(50)

                withContext(Dispatchers.IO) {
                    if (isActive) {
                        val fullData = ServerDataCache.getOrLoad(this@MetadataScherm)
                        if (isActive) {
                            withContext(Dispatchers.Main) {
                                snapshot = fullData
                                formManager.prefillTellersFromSnapshot(fullData)
                            }
                        }

                        if (isActive) {
                            try {
                                AliasManager.ensureIndexLoadedSuspend(this@MetadataScherm, saf)
                            } catch (ex: Exception) {
                                Log.w(TAG, "Alias index preload failed (non-critical): ${ex.message}")
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Background data loading failed: ${e.message}")
            }
        }
    }

    private fun initializeDropdowns() {
        formManager.bindTelpostDropdown(snapshot)
        formManager.bindWeatherDropdowns(snapshot)
    }

    /* ---------- Permissie → weer auto ---------- */

    private fun triggerInitialWeatherFetchOnce() {
        if (hasAutoFetchedWeather) return
        hasAutoFetchedWeather = true
        ensureLocationPermissionThenFetch()
    }

    private fun ensureLocationPermissionThenFetch() {
        if (weatherFetcher.hasLocationPermission()) {
            onWeerAutoClicked()
        } else {
            requestLocationPerms.launch(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                )
            )
        }
    }

    private fun onWeerAutoClicked() {
        if (isWeatherFetching) return
        isWeatherFetching = true
        weatherFetcher.setWeatherLoadingState()

        lifecycleScope.launch {
            try {
                val currentSnapshot = if (!snapshot.hasMetadataEssentials()) {
                    withContext(Dispatchers.IO) { ServerDataCache.getOrLoad(this@MetadataScherm) }
                } else {
                    snapshot
                }
                snapshot = currentSnapshot

                val loc = com.yvesds.vt5.utils.weather.WeatherManager.getLastKnownLocation(this@MetadataScherm)
                if (loc != null) {
                    val current = weatherFetcher.fetchCurrentWeather(loc.latitude, loc.longitude)

                    if (current != null) {
                        weatherFetcher.applyWeatherToForm(current, currentSnapshot)
                    } else {
                        weatherFetcher.setWeatherErrorState(getString(R.string.meta_weer_status_fout))
                        Toast.makeText(this@MetadataScherm, getString(R.string.metadata_error_weather_fetch), Toast.LENGTH_SHORT).show()
                    }
                } else {
                    weatherFetcher.setWeatherErrorState(getString(R.string.meta_weer_status_geen_locatie))
                    Toast.makeText(this@MetadataScherm, getString(R.string.metadata_error_no_location), Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error fetching weather: ${e.message}")
                weatherFetcher.setWeatherErrorState(getString(R.string.meta_weer_status_fout))
                Toast.makeText(
                    this@MetadataScherm,
                    getString(R.string.metadata_error_weather_fetch_short),
                    Toast.LENGTH_SHORT
                ).show()
            } finally {
                isWeatherFetching = false
            }
        }
    }

    private fun onAiCurrentForecastClicked() {
        if (isAiFetching) return
        isAiFetching = true
        binding.btnAiCurrentForecast.isEnabled = false

        lifecycleScope.launch {
            try {
                val loc = com.yvesds.vt5.utils.weather.WeatherManager.getLastKnownLocation(this@MetadataScherm)
                if (loc == null) {
                    Toast.makeText(this@MetadataScherm, getString(R.string.metadata_error_no_location), Toast.LENGTH_SHORT).show()
                    return@launch
                }
                val cur = com.yvesds.vt5.utils.weather.WeatherManager.fetchCurrent(loc.latitude, loc.longitude)
                if (cur != null) {
                    val selectedHour = weatherFetcher.parseHourFromText(binding.etTijd.text?.toString())
                    com.yvesds.vt5.ai.AiSuggestieFetcher.fetchAndShow(this@MetadataScherm, cur, hour = selectedHour)
                } else {
                    Toast.makeText(this@MetadataScherm, getString(R.string.metadata_error_weather_fetch_short), Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Current BSI forecast failed: ${e.message}")
                Toast.makeText(this@MetadataScherm, getString(R.string.metadata_error_weather_fetch_short), Toast.LENGTH_SHORT).show()
            } finally {
                isAiFetching = false
                binding.btnAiCurrentForecast.isEnabled = true
            }
        }
    }

    /* ---------------- Verder → counts_save (header) → SoortSelectieScherm ---------------- */

    private fun onVerderClicked() {
        if (isStartingTelling) return

        // Bewaar eventuele wijzigingen in Teller(s) ook zonder eerst focus te verlaten
        formManager.persistTellersNow()

        val telpostId = formManager.gekozenTelpostId
        if (telpostId.isNullOrBlank()) {
            val msg = getString(R.string.metadata_error_no_telpost)
            binding.tilTelpost.error = msg
            binding.rootScroll.smoothScrollTo(0, binding.cardTellingBasis.top)
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            return
        }
        binding.tilTelpost.error = null

        val creds = TrektellenAuth.getSavedCredentials(this)
        val username = creds?.first
        val password = creds?.second
        if (username.isNullOrBlank() || password.isNullOrBlank()) {
            Toast.makeText(this, getString(R.string.metadata_error_no_credentials), Toast.LENGTH_SHORT).show()
            return
        }

        // Thread-safe snapshot op Dispatchers.Main vóór de IO-upload start
        val formSnapshot = formManager.captureSnapshot()
        startTellingAndOpenSoortSelectie(telpostId, username = username, password = password, formSnapshot = formSnapshot)
    }

    private val soortSelectieLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { res ->
        if (res.resultCode == RESULT_OK) {
            val ids = res.data?.getStringArrayListExtra(SoortSelectieScherm.EXTRA_SELECTED_SOORT_IDS).orEmpty()
            formManager.gekozenTelpostId?.let { TellingSessionManager.setTelpost(it) }
            TellingSessionManager.setPreselectedSoorten(ids)
            val intent = Intent(this, com.yvesds.vt5.features.telling.TellingScherm::class.java)
            startActivity(intent)
        }
    }

    private fun startTellingAndOpenSoortSelectie(
        telpostId: String,
        username: String,
        password: String,
        formSnapshot: MetadataFormSnapshot
    ) {
        isStartingTelling = true
        binding.btnVerder.isEnabled = false

        lifecycleScope.launch {
            try {
                ProgressDialogHelper.withProgress(this@MetadataScherm, getString(R.string.metadata_preparing)) {
                    val fullSnapshot = try {
                        ServerDataCache.getOrLoad(this@MetadataScherm)
                    } catch (ex: IllegalStateException) {
                        withContext(Dispatchers.Main) {
                            showGlassErrorDialog(
                                title = getString(R.string.metadata_error_serverdata_incomplete_title),
                                message = getString(R.string.metadata_error_serverdata_incomplete_msg, ex.message ?: getString(R.string.common_unknown_error))
                            )
                        }
                        return@withProgress
                    }

                    val result = tellingStarter.startTelling(telpostId, username, password, formSnapshot, fullSnapshot)

                    if (!result.success) {
                        withContext(Dispatchers.Main) {
                            showGlassErrorDialog(
                                title = getString(R.string.metadata_error_start_failed_title),
                                message = getString(R.string.metadata_error_start_failed_msg, result.errorMessage ?: "Unknown error")
                            )
                        }
                        return@withProgress
                    }

                    AppDataStore.recordTellingTelpost(this@MetadataScherm, telpostId)

                    val isDemo = com.yvesds.vt5.core.secure.CredentialsStore(this@MetadataScherm).isDemoAccount()
                    val skipSpeciesSelection = if (isDemo) false else AppDataStore.getSkipSpeciesSelection(this@MetadataScherm)

                    if (skipSpeciesSelection) {
                        val recent30DaysIds = RecentSpeciesStore.getRecentSpeciesIds30Days(this@MetadataScherm)
                        val preselected = if (recent30DaysIds.isNotEmpty()) {
                            recent30DaysIds
                        } else {
                            fullSnapshot.siteSpeciesBySite[telpostId]?.map { it.soortid } ?: emptyList()
                        }
                        TellingSessionManager.setTelpost(telpostId)
                        TellingSessionManager.setPreselectedSoorten(preselected)

                        withContext(Dispatchers.Main) {
                            if (preserveMasterClientSession) {
                                preserveMasterClientSessionCommitted = true
                            }
                            Toast.makeText(
                                this@MetadataScherm,
                                getString(R.string.metadata_success_started, result.onlineId),
                                Toast.LENGTH_SHORT
                            ).show()

                            val intent = Intent(this@MetadataScherm, com.yvesds.vt5.features.telling.TellingScherm::class.java)
                            intent.putExtra(SoortSelectieScherm.EXTRA_TELPOST_ID, telpostId)
                            intent.putExtra("EXTRA_LIVE_MODE", true)
                            intent.putExtra("EXTRA_USERNAME", username)
                            intent.putExtra("EXTRA_PASSWORD", password)
                            startActivity(intent)
                            finish()
                        }
                    } else {
                        val speciesForTelpost = fullSnapshot.siteSpeciesBySite[telpostId]?.map { it.soortid } ?: emptyList()
                        TellingSessionManager.setTelpost(telpostId)
                        TellingSessionManager.setPreselectedSoorten(speciesForTelpost)

                        withContext(Dispatchers.Main) {
                            if (preserveMasterClientSession) {
                                preserveMasterClientSessionCommitted = true
                            }
                            Toast.makeText(
                                this@MetadataScherm,
                                getString(R.string.metadata_success_started, result.onlineId),
                                Toast.LENGTH_SHORT
                            ).show()

                            val intent = Intent(this@MetadataScherm, SoortSelectieScherm::class.java)
                            intent.putExtra(SoortSelectieScherm.EXTRA_TELPOST_ID, telpostId)
                            intent.putExtra("EXTRA_LIVE_MODE", true)
                            intent.putExtra("EXTRA_USERNAME", username)
                            intent.putExtra("EXTRA_PASSWORD", password)
                            soortSelectieLauncher.launch(intent)
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error starting telling: ${e.message}", e)
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        this@MetadataScherm,
                        getString(R.string.metadata_error_preparing, e.message ?: ""),
                        Toast.LENGTH_LONG
                    ).show()
                }
            } finally {
                isStartingTelling = false
                binding.btnVerder.isEnabled = true
            }
        }
    }

    private fun showGlassErrorDialog(title: String, message: String) {
        val dlg = AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(getString(R.string.dlg_ok), null)
            .create()
        dlg.setOnShowListener { DialogStyler.apply(dlg) }
        dlg.show()
    }

    override fun onDestroy() {
        if (preserveMasterClientSession && !preserveMasterClientSessionCommitted) {
            MasterClientRuntimeStore.clearAll()
        }
        backgroundLoadJob?.cancel()
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        preserveMasterClientSession = intent.getBooleanExtra(EXTRA_PRESERVE_MASTER_CLIENT_SESSION, false) ||
            MasterClientRuntimeStore.hasActiveRuntime()

        handleVervolgtellingIntent()
        updateSessionBadge()
    }
}
