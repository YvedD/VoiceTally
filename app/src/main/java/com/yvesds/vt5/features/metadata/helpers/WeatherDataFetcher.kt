package com.yvesds.vt5.features.metadata.helpers

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import android.view.View
import androidx.core.content.ContextCompat
import com.yvesds.vt5.R
import com.yvesds.vt5.databinding.SchermMetadataBinding
import com.yvesds.vt5.features.serverdata.model.DataSnapshot
import com.yvesds.vt5.utils.weather.Current
import com.yvesds.vt5.utils.weather.WeatherManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * WeatherDataFetcher: Handles weather data fetching, VT5 Glass status feedback,
 * and UI population.
 */
class WeatherDataFetcher(
    private val context: Context,
    private val binding: SchermMetadataBinding,
    private val formManager: MetadataFormManager
) {

    companion object {
        private const val TAG = "WeatherDataFetcher"
    }

    /**
     * Check if location permissions are granted.
     */
    fun hasLocationPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

        val coarse = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.ACCESS_COARSE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED

        return fine || coarse
    }

    /**
     * Haalt uitsluitend de actuele weergegevens op (geen ongebruikte 72-uurs forecast).
     */
    suspend fun fetchCurrentWeather(lat: Double, lon: Double): Current? = withContext(Dispatchers.IO) {
        WeatherManager.fetchCurrent(lat, lon)
    }

    /**
     * Fetch weather data and populate form fields.
     * Returns true if successful, false otherwise.
     */
    suspend fun fetchAndApplyWeather(snapshot: DataSnapshot): Boolean = withContext(Dispatchers.IO) {
        try {
            val loc = WeatherManager.getLastKnownLocation(context)
            if (loc == null) {
                Log.w(TAG, "No location available")
                return@withContext false
            }

            val cur = WeatherManager.fetchCurrent(loc.latitude, loc.longitude)
            if (cur == null) {
                Log.w(TAG, "Weather fetch failed")
                return@withContext false
            }

            withContext(Dispatchers.Main) {
                applyWeatherToForm(cur, snapshot)
            }

            return@withContext true
        } catch (e: Exception) {
            Log.e(TAG, "fetchAndApplyWeather failed: ${e.message}", e)
            return@withContext false
        }
    }

    /**
     * Toont laadstatus op de weerkaart en schakelt de weerknop tijdelijk uit.
     */
    fun setWeatherLoadingState() {
        binding.progressWeerAuto.visibility = View.VISIBLE
        binding.tvWeatherStatus.text = context.getString(R.string.meta_weer_status_laden)
        binding.tvWeatherStatus.setTextColor(ContextCompat.getColor(context, R.color.vt5_glass_subtitle_text))
        binding.btnWeerAuto.isEnabled = false
    }

    /**
     * Herstelt de weerknop en toont een duidelijke korte status bij fout / geen locatie / handmatig.
     */
    fun setWeatherErrorState(statusText: String) {
        binding.progressWeerAuto.visibility = View.GONE
        binding.btnWeerAuto.isEnabled = true
        binding.btnWeerAuto.backgroundTintList = null
        binding.btnWeerAuto.setBackgroundResource(R.drawable.vt5_btn_glass_weather_idle)
        binding.tvWeatherStatus.text = statusText
        binding.tvWeatherStatus.setTextColor(ContextCompat.getColor(context, R.color.vt5_glass_subtitle_text))
    }

    /**
     * Map fetched weather to UI fields.
     */
    fun applyWeatherToForm(
        cur: Current,
        snapshot: DataSnapshot
    ) {
        // Wind direction
        val windLabel = WeatherManager.degTo16WindLabel(cur.windDirection10m)
        val windCodes = snapshot.codesByCategory["wind"].orEmpty()
        val windLabelLower = windLabel.lowercase(Locale.getDefault())
        val codeForLabel = windCodes.find { it.value == windLabelLower }
            ?: windCodes.find { it.value == "n" }

        formManager.gekozenWindrichtingCode = codeForLabel?.value ?: "n"
        binding.acWindrichting.setText(codeForLabel?.text ?: "Noord", false)

        // Wind force (Beaufort)
        val bft = WeatherManager.msToBeaufort(cur.windSpeed10m)
        formManager.gekozenWindkracht = bft.toString()
        val windForceDisplay = if (bft == 0) "<1bf" else "${bft}bf"
        binding.acWindkracht.setText(windForceDisplay, false)

        // Cloud cover (octants)
        val achtsten = WeatherManager.cloudPercentToAchtsten(cur.cloudCover)
        formManager.gekozenBewolking = achtsten
        binding.acBewolking.setText("$achtsten/8", false)

        // Precipitation
        val rainCode = WeatherManager.precipitationToCode(cur.precipitation)
        formManager.gekozenNeerslagCode = rainCode
        val rainCodes = snapshot.codesByCategory["neerslag"].orEmpty()
        val rainLabelByValue = rainCodes.associateBy({ it.value }, { it.text })
        val rainLabel = rainLabelByValue[rainCode] ?: rainCode
        binding.acNeerslag.setText(rainLabel, false)

        // Temperature
        cur.temperature2m?.let {
            binding.etTemperatuur.setText(it.roundToInt().toString())
        }

        // Visibility
        val visMeters = WeatherManager.toVisibilityMeters(cur.visibility)
        visMeters?.let {
            binding.etZicht.setText(it.toString())
        }

        // Pressure
        cur.pressureMsl?.let {
            binding.etLuchtdruk.setText(it.roundToInt().toString())
        }

        markWeatherAutoApplied()
    }

    /**
     * Fetch both current and hourly forecast data.
     */
    @Suppress("unused")
    suspend fun fetchCurrentAndHourly(lat: Double, lon: Double): Pair<Current?, List<WeatherManager.HourlyForecast>?> = withContext(Dispatchers.IO) {
        val current = WeatherManager.fetchCurrent(lat, lon)
        val hourly = WeatherManager.fetch72HourForecast(lat, lon)
        Pair(current, hourly)
    }

    private fun markWeatherAutoApplied() {
        binding.progressWeerAuto.visibility = View.GONE
        binding.btnWeerAuto.isEnabled = true
        binding.btnWeerAuto.backgroundTintList = null
        binding.btnWeerAuto.setBackgroundResource(R.drawable.vt5_btn_glass_weather_loaded)
        val timeStr = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())
        binding.tvWeatherStatus.text = context.getString(R.string.meta_weer_status_live, timeStr)
        binding.tvWeatherStatus.setTextColor(ContextCompat.getColor(context, R.color.vt5_glass_cyan_bright))
    }

    /**
     * Helper to retrieve hour from time string "HH:mm"
     */
    fun parseHourFromText(timeStr: String?): Int? {
        return try {
            timeStr?.substringBefore(':')?.toInt()
        } catch (_: Exception) {
            null
        }
    }
}
