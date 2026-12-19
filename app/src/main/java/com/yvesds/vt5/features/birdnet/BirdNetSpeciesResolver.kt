package com.yvesds.vt5.features.birdnet

import android.content.Context
import android.util.Log
import com.yvesds.vt5.features.serverdata.model.ServerDataCache

/**
 * BirdNetSpeciesResolver - Mapt wetenschappelijke (Latijnse) en Engelse vogelnamen
 * van BirdNET-GO naar de officiële Nederlandse soortnamen uit de VT5 database (species.json).
 */
object BirdNetSpeciesResolver {

    private const val TAG = "BirdNetSpeciesResolver"

    data class ResolvedSpeciesInfo(
        val soortId: String,
        val dutchName: String
    )

    private data class SpeciesLookupIndex(
        val latinToInfo: Map<String, ResolvedSpeciesInfo>,
        val dutchToInfo: Map<String, ResolvedSpeciesInfo>
    )

    @Volatile
    private var lookupIndex: SpeciesLookupIndex? = null

    /**
     * Initialiseert de O(1) lookup-index op basis van `ServerDataCache` (species.json).
     */
    fun ensureInitialized(context: Context) {
        if (lookupIndex != null) return

        synchronized(this) {
            if (lookupIndex != null) return

            try {
                val snapshot = ServerDataCache.getCachedOrNull() ?: return
                val speciesList = snapshot.speciesById.values
                val latinMap = HashMap<String, ResolvedSpeciesInfo>(speciesList.size * 2)
                val dutchMap = HashMap<String, ResolvedSpeciesInfo>(speciesList.size * 2)

                for (sp in speciesList) {
                    val dutchName = sp.soortnaam.trim()
                    if (dutchName.isBlank()) continue
                    val info = ResolvedSpeciesInfo(sp.soortid, dutchName)

                    val latin = sp.latin.trim().lowercase()
                    if (latin.isNotBlank()) {
                        latinMap[latin] = info
                        extractBinomial(latin)?.let { binomial ->
                            latinMap.putIfAbsent(binomial, info)
                        }
                    }

                    dutchMap.putIfAbsent(dutchName.lowercase(), info)
                }

                if (latinMap.isNotEmpty() || dutchMap.isNotEmpty()) {
                    lookupIndex = SpeciesLookupIndex(latinMap, dutchMap)
                    Log.i(TAG, "BirdNetSpeciesResolver geïnitialiseerd met ${latinMap.size} Latijn-NL mappings")
                }
            } catch (e: Exception) {
                Log.w(TAG, "Kon ServerDataCache niet laden voor species mapping: ${e.message}")
            }
        }
    }

    /**
     * Vertaalt een Latijnse wetenschappelijke naam of Engelse naam naar de Nederlandse soortnaam.
     */
    fun resolveDutchName(context: Context, scientificName: String, commonName: String = ""): String {
        return resolveSpecies(context, scientificName, commonName).dutchName
    }

    /**
     * Resolvet O(1) zowel het unieke VT5 `soortid` als de Nederlandse `dutchName` van een vogel.
     */
    fun resolveSpecies(context: Context, scientificName: String, commonName: String = ""): ResolvedSpeciesInfo {
        ensureInitialized(context)
        val idx = lookupIndex

        val cleanScientific = scientificName.trim().lowercase()
        val cleanCommon = commonName.trim().lowercase()

        // 1. O(1) lookup op Latijnse naam (exact of binominaal zonder ondersoort)
        if (cleanScientific.isNotBlank() && idx != null) {
            idx.latinToInfo[cleanScientific]?.let { return it }
            extractBinomial(cleanScientific)?.let { binomial ->
                idx.latinToInfo[binomial]?.let { return it }
            }
        }

        // 2. O(1) lookup op commonName (Nederlands of Latijn)
        if (cleanCommon.isNotBlank() && idx != null) {
            idx.dutchToInfo[cleanCommon]?.let { return it }
            idx.latinToInfo[cleanCommon]?.let { return it }
        }

        // 3. Ingebouwde Engelse/veelvoorkomende vogelnamen vertaaltabel
        val fallbackMatch = COMMON_ENGLISH_TO_DUTCH[cleanCommon]
            ?: COMMON_ENGLISH_TO_DUTCH[cleanScientific]
        if (fallbackMatch != null) {
            return idx?.dutchToInfo?.get(fallbackMatch.lowercase())
                ?: ResolvedSpeciesInfo(fallbackMatch, fallbackMatch)
        }

        val fallbackName = commonName.ifBlank { scientificName.ifBlank { "Onbekende vogel" } }
        return idx?.dutchToInfo?.get(fallbackName.lowercase())
            ?: ResolvedSpeciesInfo(fallbackName, fallbackName)
    }

    private fun extractBinomial(normalizedLatin: String): String? {
        val firstSpace = normalizedLatin.indexOf(' ')
        if (firstSpace <= 0) return null
        val secondSpace = normalizedLatin.indexOf(' ', firstSpace + 1)
        if (secondSpace == -1) {
            return if (firstSpace < normalizedLatin.length - 1) normalizedLatin else null
        }
        return normalizedLatin.substring(0, secondSpace)
    }

    /**
     * Handmatige opzoektabel voor veelvoorkomende Engelse BirdNET-GO volksnamen naar Nederlands.
     */
    private val COMMON_ENGLISH_TO_DUTCH = mapOf(
        "european bee-eater" to "Bijeneter",
        "common chaffinch" to "Vink",
        "eurasian jay" to "Gaai",
        "eurasian magpie" to "Ekster",
        "barn swallow" to "Boerenzwaluw",
        "common house martin" to "Huiszwaluw",
        "sand martin" to "Oeverzwaluw",
        "bank swallow" to "Oeverzwaluw",
        "common swift" to "Gierzwaluw",
        "eurasian skylark" to "Veldleeuwerik",
        "european robin" to "Roodborst",
        "meadow pipit" to "Graspieper",
        "tree pipit" to "Boompieper",
        "water pipit" to "Waterpieper",
        "eurasian siskin" to "Sijs",
        "common redpoll" to "Barmsijs",
        "lesser redpoll" to "Kleine Barmsijs",
        "eurasian linnet" to "Kneu",
        "european goldfinch" to "Putter",
        "eurasian greenfinch" to "Groenling",
        "eurasian bullfinch" to "Goudvink",
        "hawfinch" to "Appelvink",
        "yellowhammer" to "Geelgors",
        "common reed bunting" to "Rietgors",
        "corn bunting" to "Grauwe Gors",
        "eurasian blackcap" to "Zwartkop",
        "garden warbler" to "Tuinfluiter",
        "greater whitethroat" to "Grasmus",
        "lesser whitethroat" to "Braamsluiper",
        "common chiffchaff" to "Tjiftjaf",
        "willow warbler" to "Fitis",
        "wood warbler" to "Fluiter",
        "goldcrest" to "Goudhaan",
        "firecrest" to "Vuurgoudhaan",
        "eurasian wren" to "Winterkoning",
        "white wagtail" to "Witte Kwikstaart",
        "yellow wagtail" to "Gele Kwikstaart",
        "grey wagtail" to "Grote Gele Kwikstaart",
        "common starling" to "Spreeuw",
        "eurasian blackbird" to "Merel",
        "song thrush" to "Zanglijster",
        "mistle thrush" to "Grote Lijster",
        "redwing" to "Koperwiek",
        "fieldfare" to "Kramsvogel",
        "common wood pigeon" to "Houtduif",
        "stock dove" to "Holenduif",
        "eurasian collared dove" to "Turkse Tortel",
        "european turtle dove" to "Zomertortel",
        "common buzzard" to "Buizerd",
        "eurasian buzzard" to "Buizerd",
        "honey buzzard" to "Wespendief",
        "eurasian sparrowhawk" to "Sperwer",
        "northern goshawk" to "Havik",
        "common kestrel" to "Torenvalk",
        "eurasian hobby" to "Boomvalk",
        "peregrine falcon" to "Slechtvalk",
        "western osprey" to "Visarend",
        "white-tailed eagle" to "Zeearend",
        "red kite" to "Rode Wouw",
        "black kite" to "Zwarte Wouw",
        "western marsh harrier" to "Bruine Kiekendief",
        "hen harrier" to "Blauwe Kiekendief",
        "montagu's harrier" to "Grauwe Kiekendief",
        "eurasian spoonbill" to "Lepelaar",
        "gray heron" to "Blauwe Reiger",
        "grey heron" to "Blauwe Reiger",
        "great egret" to "Grote Zilverreiger",
        "little egret" to "Kleine Zilverreiger",
        "white stork" to "Ooievaar",
        "black stork" to "Zwarte Ooievaar",
        "mallard" to "Wilde Eend",
        "gadwall" to "Krakeend",
        "eurasian wigeon" to "Smient",
        "eurasian teal" to "Wintertaling",
        "garganey" to "Zomertaling",
        "northern shoveler" to "Slobeend",
        "northern pintail" to "Pijlstaart",
        "tufted duck" to "Kuifeend",
        "common pochard" to "Tafeleend",
        "common goldeneye" to "Brilduiker",
        "smew" to "Nonnetje",
        "goosander" to "Grote Zaagbek",
        "red-breasted merganser" to "Middelste Zaagbek",
        "great cormorant" to "Aalscholver",
        "eurasian coot" to "Meerkoet",
        "common moorhen" to "Waterhoen",
        "common crane" to "Kraanvogel",
        "eurasian curlew" to "Wulp",
        "whimbrel" to "Regenwulp",
        "black-tailed godwit" to "Grutto",
        "bar-tailed godwit" to "Rosse Grutto",
        "ruddy turnstone" to "Steenloper",
        "red knot" to "Kanoet",
        "sanderling" to "Drieteenstrandloper",
        "dunlin" to "Bonte Strandloper",
        "little stint" to "Kleine Strandloper",
        "common snipe" to "Watersnip",
        "jack snipe" to "Bokje",
        "eurasian woodcock" to "Houtsnip",
        "common greenshank" to "Groenpootruiter",
        "common redshank" to "Tureluur",
        "spotted redshank" to "Zwarte Ruiter",
        "wood sandpiper" to "Bosruiter",
        "green sandpiper" to "Witgat",
        "common sandpiper" to "Oeverloper",
        "black-headed gull" to "Kokmeeuw",
        "mew gull" to "Stormmeeuw",
        "common gull" to "Stormmeeuw",
        "herring gull" to "Zilvermeeuw",
        "lesser black-backed gull" to "Kleine Mantelmeeuw",
        "great black-backed gull" to "Grote Mantelmeeuw",
        "mediterranean gull" to "Zwartkopmeeuw",
        "little gull" to "Dwergmeeuw",
        "sandwich tern" to "Grote Stern",
        "common tern" to "Visdief",
        "arctic tern" to "Noordse Stern",
        "little tern" to "Dwergstern",
        "black tern" to "Zwarte Stern"
    )
}
