package com.yvesds.vt5.core.database.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.text.Html
import android.util.Log
import android.view.MotionEvent
import android.widget.ArrayAdapter
import android.widget.PopupMenu
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.lifecycle.lifecycleScope
import com.yvesds.vt5.R
import com.yvesds.vt5.ai.SiteContextResolver
import com.yvesds.vt5.core.database.entities.TelpostLocatie
import com.yvesds.vt5.core.database.entities.TelpostLocatiesRoot
import com.yvesds.vt5.core.opslag.SaFStorageHelper
import com.yvesds.vt5.core.ui.FloatingInfoDialog
import com.yvesds.vt5.databinding.SchermTelpostBeheerBinding
import com.yvesds.vt5.features.serverdata.model.CodeItemSlim
import com.yvesds.vt5.features.serverdata.model.ServerDataCache
import com.yvesds.vt5.features.serverdata.model.SiteItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.osmdroid.config.Configuration
import org.osmdroid.events.MapEventsReceiver
import org.osmdroid.tileprovider.tilesource.OnlineTileSourceBase
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.util.MapTileIndex
import org.osmdroid.views.overlay.MapEventsOverlay
import org.osmdroid.views.overlay.Marker
import java.util.Locale

/**
 * TelpostBeheerActiviteit - Beheer van telpost-coördinaten en ecologische/migratie-metadata.
 *
 * - Telpostnamen en standaard r1/r2 richtingen komen uit `sites.json` (via ServerDataCache).
 * - 16-traps windroos-richtingen komen uit `codes.json` (categorie "wind", exclusief "var").
 * - Opslag gebeurt in `Documents/VT5/assets/telpost_metadata.json` met automatische fallback
 *   naar `Documents/VT5/serverdata/telpost_locaties.json` bij het inlezen.
 */
class TelpostBeheerActiviteit : AppCompatActivity() {

    private lateinit var binding: SchermTelpostBeheerBinding
    private lateinit var saf: SaFStorageHelper

    private var selectedTelpostId: String? = null
    private var selectedBiotoop: String? = null
    private var selectedTrekVoorjaarCode: String? = null
    private var selectedTrekNajaarCode: String? = null
    private var pendingSelectedId: String? = null
    private var pendingSelectedPoint: GeoPoint? = null

    // LinkedHashMap behoudt invoegvolgorde zodat de eerste telpost de Hoofdtelpost blijft
    private val allLocaties = linkedMapOf<String, TelpostLocatie>()
    private val overviewMarkers = mutableMapOf<String, Marker>()
    private var sitesById = mapOf<String, SiteItem>()
    private var windDirectionCodes = listOf<CodeItemSlim>()

    private val jsonFormat = Json {
        prettyPrint = true
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val requestPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (isGranted) zoomToMyLocation()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val ctx = applicationContext
        Configuration.getInstance().load(ctx, getSharedPreferences("osmdroid", MODE_PRIVATE))
        Configuration.getInstance().userAgentValue = packageName

        binding = SchermTelpostBeheerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        saf = SaFStorageHelper(this)

        setupMap()
        setupBiotoopDropdown()
        loadData()

        binding.btnTerug.setOnClickListener { finish() }
        binding.btnInfoTelpostBeheer.setOnClickListener { showTelpostBeheerInfoDialog(forceShow = true) }
        binding.btnSave.setOnClickListener { saveCurrentLocatie() }
        binding.btnReset.setOnClickListener { confirmResetAll() }
        binding.fabMyLocation.setOnClickListener { ensurePermissionAndZoom() }
        binding.fabLayers.setOnClickListener { showLayerPopup() }

        binding.cbToonZusterposten.setOnCheckedChangeListener { _, _ -> drawAllMarkers() }
        binding.cbToonAlleTelposten.setOnCheckedChangeListener { _, _ -> drawAllMarkers() }

        showTelpostBeheerInfoDialog(forceShow = false)
    }

    private fun isTelpostInfoHidden(): Boolean {
        return getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .getBoolean(KEY_TELPOST_BEHEER_INFO_HIDDEN, false)
    }

    private fun setTelpostInfoHidden(hidden: Boolean) {
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE).edit {
            putBoolean(KEY_TELPOST_BEHEER_INFO_HIDDEN, hidden)
        }
    }

    private fun showTelpostBeheerInfoDialog(forceShow: Boolean) {
        val currentlyHidden = isTelpostInfoHidden()
        if (!forceShow && currentlyHidden) return

        val htmlBody = Html.fromHtml(
            """
            <b>Welkom bij Telpost Beheer!</b><br/>
            Op dit scherm leg je de exacte plek en eigenschappen van jouw telpost(en) vast. Zo weet VoiceTally waar je telt en kan de app het juiste weer en slimmere trekprognoses berekenen.<br/><br/>
            <b>Stap 1 — Kies je telpost</b><br/>
            Tik bovenaan op <i>'Selecteer een telpost...'</i> en kies je telpost uit de lijst. Deze namen komen automatisch uit je Trektellen.nl gegevens (<i>sites.json</i>).<br/><br/>
            <b>Stap 2 — Zet de speld op de kaart</b><br/>
            Tik op de kaart op de exacte plek waar je staat te tellen:<br/>
            • <b>In- en uitzoomen:</b> gebruik twee vingers op de kaart.<br/>
            • <b>Kaarttype wisselen:</b> tik op de bovenste blauwe knop op de kaart voor <i>Standaard</i>, <i>Satelliet</i> of <i>Topografisch</i>.<br/>
            • <b>Mijn GPS-locatie:</b> tik op de onderste blauwe knop om direct naar jouw huidige positie te springen.<br/><br/>
            <b>Stap 3 — Vul de kenmerken van je telpost in</b><br/>
            • <b>Biotoop / Habitat:</b> kies het landschap rond je telpost (bijv. Kust / Zee, Duinen, Polder of Bos).<br/>
            • <b>Pelagic (Zicht op Zee):</b> vink dit <i>alleen</i> aan als je rechtstreeks over open zee kijkt (voor echte zeevogels zoals Jan-van-Gent of pijlstormvogels). Voor binnenland- of duinposten zonder zicht op zee laat je dit uit.<br/>
            • <b>Trekrichting voorjaar &amp; najaar:</b> kies de hoofdrichting waarin de vogels langstrekken uit de 16 windrichtingen (bijv. <i>NO</i> in het voorjaar en <i>ZW</i> in het najaar). Als deze al bekend zijn in <i>sites.json</i>, worden ze automatisch vooringevuld.<br/><br/>
            <b>Stap 4 — Opslaan</b><br/>
            Tik op <b>'Locatie Opslaan'</b>. Je gegevens worden veilig bewaard in <i>Documents/VT5/assets/telpost_metadata.json</i>.<br/><br/>
            <b>Goed om te weten — Hoofdtelpost &amp; 35 km-cirkel</b><br/>
            De allereerste telpost die je bewaart, wordt automatisch je <b>hoofdtelpost</b> (het middelpunt van de blauwe 35 km-cirkel voor regionale weerdata en trekcurves). Met de twee vinkjes onderaan bepaal je of je zusterposten of alle telposten op de kaart wilt zien.<br/><br/>
            <i>Tip: Je kunt deze uitleg altijd opnieuw openen (of weer inschakelen) via het (i)-icoon rechtsboven.</i>
            """.trimIndent(),
            Html.FROM_HTML_MODE_LEGACY
        )

        FloatingInfoDialog.show(
            context = this,
            title = getString(R.string.telpost_beheer_info_title),
            bodyText = htmlBody,
            headerDrawableResId = R.drawable.kraanvogels_bckgrnd,
            closeButtonText = getString(R.string.telpost_beheer_info_close),
            showDontShowAgainOption = true,
            dontShowAgainText = getString(R.string.telpost_beheer_info_dont_show_again),
            initialDontShowAgainChecked = currentlyHidden,
            onDontShowAgainChecked = { hidden ->
                setTelpostInfoHidden(hidden)
            }
        )
    }

    private fun setupBiotoopDropdown() {
        val adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, BIOTOOP_OPTIES)
        binding.acBiotoop.setAdapter(adapter)
        binding.acBiotoop.setOnItemClickListener { _, _, pos, _ ->
            selectedBiotoop = BIOTOOP_OPTIES.getOrNull(pos)
        }
    }

    private fun setupDirectionDropdowns(codes: List<CodeItemSlim>) {
        windDirectionCodes = codes
        val labels = codes.map { it.text }

        val voorjaarAdapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, labels)
        binding.acTrekVoorjaar.setAdapter(voorjaarAdapter)
        binding.acTrekVoorjaar.setOnItemClickListener { _, _, pos, _ ->
            selectedTrekVoorjaarCode = windDirectionCodes.getOrNull(pos)?.value
        }

        val najaarAdapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, labels)
        binding.acTrekNajaar.setAdapter(najaarAdapter)
        binding.acTrekNajaar.setOnItemClickListener { _, _, pos, _ ->
            selectedTrekNajaarCode = windDirectionCodes.getOrNull(pos)?.value
        }
    }

    private fun buildSorted16WindCodes(rawWindCodes: List<CodeItemSlim>): List<CodeItemSlim> {
        val byValue = rawWindCodes
            .filterNot { it.value.equals("var", ignoreCase = true) }
            .associateBy { it.value.lowercase(Locale.ROOT) }

        if (byValue.isEmpty()) {
            return COMPASS_16_ORDER.map { code ->
                val label = COMPASS_16_FALLBACK_LABELS[code] ?: code.uppercase(Locale.ROOT)
                CodeItemSlim(category = "wind", text = label, value = code)
            }
        }

        val ordered = COMPASS_16_ORDER.mapNotNull { byValue[it] }.toMutableList()
        val remaining = byValue.values.filter { item ->
            ordered.none { it.value.equals(item.value, ignoreCase = true) }
        }
        ordered.addAll(remaining)
        return ordered
    }

    private fun confirmResetAll() {
        AlertDialog.Builder(this)
            .setTitle(R.string.telpost_beheer_reset_confirm_title)
            .setMessage(R.string.telpost_beheer_reset_confirm_msg)
            .setPositiveButton(R.string.beheer_verwijderen) { _, _ -> resetAllLocaties() }
            .setNegativeButton(R.string.annuleer, null)
            .show()
    }

    private fun resetAllLocaties() {
        allLocaties.clear()
        pendingSelectedId = null
        pendingSelectedPoint = null
        lifecycleScope.launch(Dispatchers.IO) {
            val emptyRoot = TelpostLocatiesRoot(emptyList())
            val jsonStr = jsonFormat.encodeToString(emptyRoot)
            val ok = saf.writeTelpostMetadataJson(jsonStr)
            withContext(Dispatchers.Main) {
                if (ok) {
                    drawAllMarkers()
                    binding.tvCoords.text = getString(R.string.telpost_beheer_coords_empty)
                    clearMetadataFields()
                    Toast.makeText(this@TelpostBeheerActiviteit, getString(R.string.telpost_beheer_all_cleared_toast), Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun clearMetadataFields() {
        selectedBiotoop = null
        selectedTrekVoorjaarCode = null
        selectedTrekNajaarCode = null
        binding.acBiotoop.setText("", false)
        binding.cbIsPelagic.isChecked = false
        binding.acTrekVoorjaar.setText("", false)
        binding.acTrekNajaar.setText("", false)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupMap() {
        binding.mapView.setTileSource(TileSourceFactory.MAPNIK)
        binding.mapView.setMultiTouchControls(true)
        binding.mapView.controller.setZoom(DEFAULT_MAP_ZOOM)
        binding.mapView.controller.setCenter(GeoPoint(51.2, 4.4))

        // Voorkom dat een omliggende ScrollView (op telefoons) kaart-gebaren wegkaapt
        binding.mapView.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE ->
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    v.parent?.requestDisallowInterceptTouchEvent(false)
            }
            false
        }

        val eventsOverlay = MapEventsOverlay(object : MapEventsReceiver {
            override fun singleTapConfirmedHelper(p: GeoPoint): Boolean {
                if (selectedTelpostId == null) {
                    Toast.makeText(this@TelpostBeheerActiviteit, getString(R.string.telpost_beheer_select_site_first), Toast.LENGTH_SHORT).show()
                    return false
                }
                updateMarkerAtPoint(p)
                return true
            }

            override fun longPressHelper(p: GeoPoint): Boolean = false
        })
        binding.mapView.overlays.add(eventsOverlay)
    }

    private fun loadData() {
        lifecycleScope.launch(Dispatchers.Main) {
            // 1. Sites (sites.json) & 16-traps windroos (codes.json) laden via ServerDataCache
            val snapshot = try {
                withContext(Dispatchers.IO) { ServerDataCache.getOrLoad(this@TelpostBeheerActiviteit) }
            } catch (e: Exception) {
                Log.e(TAG, "ServerDataCache load failed: ${e.message}")
                null
            }

            val sites = snapshot?.sitesById?.values
                ?.sortedBy { it.telpostnaam.lowercase(Locale.getDefault()) }
                ?: emptyList()
            sitesById = sites.associateBy { it.telpostid }

            val adapter = ArrayAdapter(
                this@TelpostBeheerActiviteit,
                android.R.layout.simple_list_item_1,
                sites.map { it.telpostnaam }
            )
            binding.acTelpost.setAdapter(adapter)
            binding.acTelpost.setOnItemClickListener { parent, _, pos, _ ->
                val selectedName = parent.getItemAtPosition(pos).toString()
                selectedTelpostId = sites.find { it.telpostnaam == selectedName }?.telpostid
                showLocatieForSelected()
            }

            val windCodes = buildSorted16WindCodes(snapshot?.codesByCategory?.get("wind").orEmpty())
            setupDirectionDropdowns(windCodes)

            // 2. Metadata laden uit assets/telpost_metadata.json (met fallback naar serverdata/telpost_locaties.json)
            val json = withContext(Dispatchers.IO) { saf.readTelpostMetadataJson() }
            allLocaties.clear()
            if (!json.isNullOrBlank()) {
                try {
                    val root = jsonFormat.decodeFromString<TelpostLocatiesRoot>(json)
                    root.locaties.forEach { allLocaties[it.telpostid] = it }
                } catch (e: Exception) {
                    Log.e(TAG, "JSON load failed: ${e.message}")
                }
            }

            // 3. ALTIJD tekenen, ook bij lege lijst
            drawAllMarkers()
        }
    }

    private fun drawAllMarkers() {
        binding.mapView.overlays.removeAll { it is Marker || it is org.osmdroid.views.overlay.Polygon }
        overviewMarkers.clear()

        val toonZusterposten = binding.cbToonZusterposten.isChecked
        val toonAlle = binding.cbToonAlleTelposten.isChecked

        val siteList = allLocaties.values.toList()
        val anchorSite = siteList.firstOrNull()
        val selectedLoc = selectedTelpostId?.let { allLocaties[it] }
        val activeSelectedPoint = selectedTelpostId?.let { id ->
            pendingSelectedPoint?.takeIf { pendingSelectedId == id }
                ?: selectedLoc?.let { GeoPoint(it.latitude, it.longitude) }
        }

        // 1. 35km cirkel: schuift direct mee naar de gekozen telpost (fallback naar hoofdtelpost)
        if (toonZusterposten) {
            val circleCenter = activeSelectedPoint
                ?: anchorSite?.let { GeoPoint(it.latitude, it.longitude) }
            circleCenter?.let { center ->
                val circle = org.osmdroid.views.overlay.Polygon(binding.mapView)
                circle.points = org.osmdroid.views.overlay.Polygon.pointsAsCircle(
                    center,
                    CLUSTER_RADIUS_METERS
                )
                circle.fillPaint.color = Color.parseColor("#3000BCD4")
                circle.outlinePaint.color = Color.parseColor("#FF00BCD4")
                circle.outlinePaint.strokeWidth = 3f
                circle.infoWindow = null // ESSENTIEEL: Voorkomt dat de cirkel kaart-kliks absorbeert!
                binding.mapView.overlays.add(circle)
            }
        }

        // Bepaal de Zicht-op-Zee (Pelagic) status van de huidig geselecteerde telpost
        val selectedHasSeaView = selectedLoc?.let { SiteContextResolver.hasSeaView(it) }

        // 2. Markers
        siteList.forEach { loc ->
            val id = loc.telpostid

            val isSelected = (id == selectedTelpostId)
            val hasSeaView = SiteContextResolver.hasSeaView(loc)

            val showMarker = when {
                toonAlle -> true
                isSelected -> true
                toonZusterposten -> {
                    if (selectedHasSeaView != null) {
                        hasSeaView == selectedHasSeaView
                    } else if (anchorSite != null) {
                        hasSeaView == SiteContextResolver.hasSeaView(anchorSite)
                    } else {
                        true
                    }
                }
                else -> true
            }

            if (!showMarker) return@forEach

            val markerPoint = if (isSelected && pendingSelectedId == id && pendingSelectedPoint != null) {
                pendingSelectedPoint!!
            } else {
                GeoPoint(loc.latitude, loc.longitude)
            }

            val marker = Marker(binding.mapView)
            marker.position = markerPoint
            marker.setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
            marker.title = sitesById[id]?.telpostnaam ?: loc.telpostnaam ?: "Telpost $id"

            if (isSelected) {
                marker.icon = ContextCompat.getDrawable(this, R.drawable.ic_marker_telpost_selected)
                marker.alpha = 1.0f
                marker.showInfoWindow()
            } else {
                marker.icon = ContextCompat.getDrawable(this, R.drawable.ic_marker_telpost_normal)
                marker.alpha = 0.8f
            }

            binding.mapView.overlays.add(marker)
            overviewMarkers[id] = marker
        }

        // Als de gekozen telpost nog niet opgeslagen was maar al wel op de kaart is geprikt
        val selId = selectedTelpostId
        if (selId != null && selId !in overviewMarkers && pendingSelectedId == selId && pendingSelectedPoint != null) {
            val marker = Marker(binding.mapView)
            marker.position = pendingSelectedPoint!!
            marker.setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
            marker.title = sitesById[selId]?.telpostnaam ?: "Telpost $selId"
            marker.icon = ContextCompat.getDrawable(this, R.drawable.ic_marker_telpost_selected)
            marker.alpha = 1.0f
            marker.showInfoWindow()
            binding.mapView.overlays.add(marker)
            overviewMarkers[selId] = marker
        }

        if (anchorSite != null && selectedTelpostId == null) {
            binding.mapView.controller.setCenter(GeoPoint(anchorSite.latitude, anchorSite.longitude))
        } else if (allLocaties.isNotEmpty() && selectedTelpostId == null) {
            val avgLat = allLocaties.values.map { it.latitude }.average()
            val avgLon = allLocaties.values.map { it.longitude }.average()
            binding.mapView.controller.setCenter(GeoPoint(avgLat, avgLon))
        }
        binding.mapView.invalidate()
    }

    private fun showLocatieForSelected() {
        val id = selectedTelpostId ?: return
        pendingSelectedId = null
        pendingSelectedPoint = null
        val loc = allLocaties[id]
        val site = sitesById[id]

        if (loc != null) {
            binding.tvCoords.text = String.format(
                Locale.getDefault(),
                "Locatie: %.6f, %.6f",
                loc.latitude,
                loc.longitude
            )
        } else {
            binding.tvCoords.text = getString(R.string.telpost_beheer_coords_empty)
        }

        // Biotoop
        selectedBiotoop = loc?.biotoop?.takeIf { it.isNotBlank() }
        binding.acBiotoop.setText(selectedBiotoop.orEmpty(), false)

        // Pelagic (gebruik expliciete waarde indien opgeslagen, anders afstand-tot-kust als voorstel)
        binding.cbIsPelagic.isChecked = when {
            loc?.isPelagic != null -> loc.isPelagic
            loc != null -> SiteContextResolver.hasSeaView(loc.latitude, loc.longitude)
            else -> false
        }

        // Trekrichting Voorjaar (gebruik opgeslagen waarde, of voorstel uit sites.json r2)
        val rawSpring = loc?.trekrichtingVoorjaar?.takeIf { it.isNotBlank() }
            ?: site?.r2?.takeIf { it.isNotBlank() && !it.equals("nvt", ignoreCase = true) }
        val springCode = findWindCode(rawSpring)
        selectedTrekVoorjaarCode = springCode?.value
        binding.acTrekVoorjaar.setText(springCode?.text.orEmpty(), false)

        // Trekrichting Najaar (gebruik opgeslagen waarde, of voorstel uit sites.json r1)
        val rawAutumn = loc?.trekrichtingNajaar?.takeIf { it.isNotBlank() }
            ?: site?.r1?.takeIf { it.isNotBlank() && !it.equals("nvt", ignoreCase = true) }
        val autumnCode = findWindCode(rawAutumn)
        selectedTrekNajaarCode = autumnCode?.value
        binding.acTrekNajaar.setText(autumnCode?.text.orEmpty(), false)

        // Teken direct opnieuw zodat de 35km-polygoon per-direct op de gekozen telpost centreert
        drawAllMarkers()

        if (loc != null) {
            val point = GeoPoint(loc.latitude, loc.longitude)
            binding.mapView.controller.animateTo(point, DEFAULT_MAP_ZOOM, null)
        }
    }

    private fun findWindCode(raw: String?): CodeItemSlim? {
        val query = raw?.trim()?.takeIf { it.isNotBlank() } ?: return null
        return windDirectionCodes.find { it.value.equals(query, ignoreCase = true) }
            ?: windDirectionCodes.find { it.text.equals(query, ignoreCase = true) }
    }

    private fun updateMarkerAtPoint(p: GeoPoint) {
        val id = selectedTelpostId ?: return
        pendingSelectedId = id
        pendingSelectedPoint = p
        binding.tvCoords.text = String.format(
            Locale.getDefault(),
            "Locatie: %.6f, %.6f",
            p.latitude,
            p.longitude
        )
        // Herteken direct zodat zowel de marker als de 35km-polygoon direct meeschuiven
        drawAllMarkers()
    }

    private fun saveCurrentLocatie() {
        val id = selectedTelpostId
        if (id == null) {
            Toast.makeText(this, getString(R.string.telpost_beheer_select_site_first), Toast.LENGTH_SHORT).show()
            return
        }
        val marker = overviewMarkers[id]
        if (marker == null) {
            Toast.makeText(this, getString(R.string.telpost_beheer_tap_map_first), Toast.LENGTH_SHORT).show()
            return
        }
        val p = marker.position
        val siteName = sitesById[id]?.telpostnaam ?: allLocaties[id]?.telpostnaam

        allLocaties[id] = TelpostLocatie(
            telpostid = id,
            latitude = p.latitude,
            longitude = p.longitude,
            telpostnaam = siteName,
            isPelagic = binding.cbIsPelagic.isChecked,
            biotoop = selectedBiotoop?.takeIf { it.isNotBlank() },
            trekrichtingVoorjaar = selectedTrekVoorjaarCode?.takeIf { it.isNotBlank() },
            trekrichtingNajaar = selectedTrekNajaarCode?.takeIf { it.isNotBlank() }
        )
        pendingSelectedId = null
        pendingSelectedPoint = null

        drawAllMarkers()

        lifecycleScope.launch(Dispatchers.IO) {
            val root = TelpostLocatiesRoot(allLocaties.values.toList())
            val jsonStr = jsonFormat.encodeToString(root)
            val ok = saf.writeTelpostMetadataJson(jsonStr)
            withContext(Dispatchers.Main) {
                if (ok) {
                    Toast.makeText(
                        this@TelpostBeheerActiviteit,
                        getString(R.string.telpost_beheer_saved_metadata_toast, siteName ?: id),
                        Toast.LENGTH_SHORT
                    ).show()
                } else {
                    Toast.makeText(this@TelpostBeheerActiviteit, getString(R.string.telpost_beheer_save_failed_toast), Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun showLayerPopup() {
        val popup = PopupMenu(this, binding.fabLayers)
        popup.menu.add(0, 1, 0, getString(R.string.telpost_beheer_layer_standard))
        popup.menu.add(0, 2, 1, getString(R.string.telpost_beheer_layer_satellite))
        popup.menu.add(0, 3, 2, getString(R.string.telpost_beheer_layer_topo))
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> binding.mapView.setTileSource(TileSourceFactory.MAPNIK)
                2 -> {
                    val esriSat = object : OnlineTileSourceBase(
                        "EsriSat",
                        0,
                        19,
                        256,
                        "",
                        arrayOf("https://server.arcgisonline.com/ArcGIS/rest/services/World_Imagery/MapServer/tile/"),
                        "© Esri"
                    ) {
                        override fun getTileURLString(p: Long): String =
                            baseUrl + MapTileIndex.getZoom(p) + "/" + MapTileIndex.getY(p) + "/" + MapTileIndex.getX(p)
                    }
                    binding.mapView.setTileSource(esriSat)
                }
                3 -> binding.mapView.setTileSource(TileSourceFactory.OpenTopo)
            }
            true
        }
        popup.show()
    }

    private fun ensurePermissionAndZoom() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
            zoomToMyLocation()
        } else {
            requestPermissionLauncher.launch(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }

    private fun zoomToMyLocation() {
        val lm = getSystemService(LOCATION_SERVICE) as android.location.LocationManager
        try {
            val l = lm.getLastKnownLocation(android.location.LocationManager.GPS_PROVIDER)
                ?: lm.getLastKnownLocation(android.location.LocationManager.NETWORK_PROVIDER)
            l?.let {
                val p = GeoPoint(it.latitude, it.longitude)
                binding.mapView.controller.animateTo(p)
                binding.mapView.controller.setZoom(17.0)
                if (selectedTelpostId != null) updateMarkerAtPoint(p)
            }
        } catch (_: SecurityException) {
        }
    }

    override fun onResume() {
        super.onResume()
        binding.mapView.onResume()
    }

    override fun onPause() {
        super.onPause()
        binding.mapView.onPause()
    }

    companion object {
        private const val TAG = "TelpostBeheer"
        private const val PREFS_NAME = "vt5_prefs"
        private const val KEY_TELPOST_BEHEER_INFO_HIDDEN = "pref_telpost_beheer_info_hidden"
        private const val DEFAULT_MAP_ZOOM = 7.0
        private const val CLUSTER_RADIUS_METERS = 35000.0

        private val BIOTOOP_OPTIES = listOf(
            "Kust / Zee",
            "Duinen",
            "Polder / Open landschap",
            "Bos / Park",
            "Heide",
            "Moeras / Riviervallei",
            "Stedelijk",
            "Overig"
        )

        private val COMPASS_16_ORDER = listOf(
            "n", "nno", "no", "ono",
            "o", "ozo", "zo", "zzo",
            "z", "zzw", "zw", "wzw",
            "w", "wnw", "nw", "nnw"
        )

        private val COMPASS_16_FALLBACK_LABELS = mapOf(
            "n" to "Noord",
            "o" to "Oost",
            "z" to "Zuid",
            "w" to "West"
        )
    }
}
