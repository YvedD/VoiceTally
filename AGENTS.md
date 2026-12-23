# AGENTS.md
> **BELANGRIJK:** Lees en volg bij elke taak ook strikt alle architectuur-, UI- en veiligheidsregels uit `GEMINI.md` in de root.

## 1. App-doel & Tech Stack
VoiceTally vereenvoudigt het inspreken en vastleggen van vogeltrekwaarnemingen op een telpost. De app bevat Bio Statistic Intelligence voor analyse/voorspellingen en gebruikt Room voor lokale, zorgvuldige opslag.
- Kotlin; Android Views/XML (geen Jetpack Compose; View Binding).
- Activity-georiënteerde architectuur met deels MVVM (ViewModel, StateFlow, repositories).
- Navigatie via expliciete `Intent`/`startActivity`; geen Navigation Component-graaf.
- Geen Hilt/Koin aangetroffen; gedeelde app-state en clients via `VT5App`.
- Room voor lokale database; OkHttp en Kotlin Serialization voor netwerkverkeer; coroutines.

## 2. Exacte Mappenstructuur (Plattegrond)
Broncode-root: `app/src/main/java/com/yvesds/vt5/`

```text
vt5/                         -> Applicatiebasis en gedeelde startpunten
├── ai/                      -> BSI-scores en voorspellingen
├── core/                    -> Gedeelde infrastructuur en componenten
│   ├── app/                 -> Levenscyclus en alarmhulpmiddelen
│   ├── database/            -> Room-opslag en databasebeheer
│   │   ├── batch/           -> Bulkimport en batchverwerking
│   │   ├── dao/             -> Room-databasequery's en toegang
│   │   ├── entities/        -> Persistent opgeslagen datamodellen
│   │   ├── repository/      -> Database- en opslaglogica
│   │   ├── ui/              -> Databasebeheer en schermen
│   │   └── weather/         -> Weerdata en archiefverrijking
│   ├── import/              -> CSV-import en importregels
│   ├── opslag/              -> Opslag- en loghulpmiddelen
│   ├── secure/              -> Beveiligde credentials en helpers
│   └── ui/                  -> Gedeelde UI-componenten
├── features/                -> Functionele app-onderdelen
│   ├── alias/               -> Soortaliasbeheer en aliassen
│   │   ├── helpers/         -> Aliasimport en indexering
│   │   └── ui/              -> Aliassen beheren en schermen
│   ├── annotation/          -> Waarnemingsnotities en annotaties
│   ├── birdnet/             -> BirdNET-integratie en configuratie
│   ├── export/              -> Waarnemingsdata exporteren
│   │   └── ui/              -> Exportscherm en exporttests
│   ├── masterClient/        -> Master-client sessiecoördinatie
│   │   └── protocol/        -> Master-client berichtprotocol
│   ├── metadata/            -> Telpost- en sessiemetadata
│   │   ├── helpers/         -> Metadataformulier en helpers
│   │   └── ui/              -> Metadata invoeren en schermen
│   ├── opstart/             -> Installatie en onboarding-flow
│   │   ├── helpers/         -> Opstartondersteuning en hulpfuncties
│   │   ├── ui/              -> Installatie- en opstartscherm
│   │   └── usecases/        -> Opstart- en serveracties
│   ├── recent/              -> Recent gekozen vogelsoorten
│   ├── serverdata/          -> Servergegevens en modellen
│   │   ├── helpers/         -> Serverdata omzetten en verwerken
│   │   └── model/           -> Serverdata- en API-modellen
│   ├── soort/               -> Vogelsoorten zoeken en kiezen
│   │   └── ui/              -> Soortselectie en schermen
│   ├── speech/              -> Spraakherkenning en soortmatching
│   │   └── helpers/         -> Spraak- en matchhulpfuncties
│   ├── telling/             -> Tel- en waarnemingssessies
│   └── update/              -> App-updates en updatebeheer
├── hoofd/                   -> Hoofdscherm en instellingen
├── net/                     -> Serverclients en API-modellen
├── network/                 -> Uploads en netwerkherstel
├── splash/                  -> Splash- en opstartscherm
└── utils/                   -> Algemene herbruikbare hulpfuncties
    └── weather/             -> Weergerelateerde hulpfuncties
```

Andere belangrijke bronnen: `app/src/main/res/` (Android-resources), `app/src/main/assets/` en `app/src/main/images/`. Er is één app-module; geen extra feature-module aangetroffen.

## 3. Belangrijke Bestanden
- XML-layouts (telefoon & tablet) en teksten: `app/src/main/res/layout/`, `app/src/main/res/layout-sw600dp/` en `app/src/main/res/values/strings.xml`.
- Launcher/startpunt: `app/src/main/java/com/yvesds/vt5/splash/SplashActiviteit.kt` (geen `MainActivity`); hoofdscherm: `app/src/main/java/com/yvesds/vt5/hoofd/HoofdActiviteit.kt`.
- Activiteitenregistratie en startconfiguratie: `app/src/main/AndroidManifest.xml`.
- Navigatie: geen navigatiegraaf; schermwissels staan in Activities via expliciete Intents.
- App-initialisatie/gedeelde state: `app/src/main/java/com/yvesds/vt5/VT5App.kt`.
- BSI: `app/src/main/java/com/yvesds/vt5/ai/`.
- Room: `app/src/main/java/com/yvesds/vt5/core/database/`.
- Thema: `app/src/main/res/values/themes.xml`; kleuren: `app/src/main/res/values/colors.xml` en `app/src/main/res/values/colors_vt5_glass.xml`.
- Themahelper: `app/src/main/java/com/yvesds/vt5/core/ui/VT5GlassTheme.kt`.
- Versies: `gradle/libs.versions.toml`.
- App-buildconfiguratie: `app/build.gradle.kts`; projectbuild: `build.gradle.kts`; wrapper: `gradlew` / `gradlew.bat`.
- XML-layouts en teksten: `app/src/main/res/layout/` en `app/src/main/res/values/strings.xml`.

## 4. Build & Test Commando's
Voer vanuit de project-root uit (Windows PowerShell):
- Debug-APK bouwen: `.\gradlew.bat :app:assembleDebug`
- Unit-tests: `.\gradlew.bat :app:testDebugUnitTest`
- Instrumentatietests: `.\gradlew.bat :app:connectedDebugAndroidTest`

De app-configuratie schakelt momenteel test- en connected-testtaken uit; testcommando's kunnen daarom als uitgeschakeld eindigen. Op Unix/macOS is de wrapper `./gradlew`.

## 5. Vibe-Coder Werkregels voor de Agent
- Lees ALTIJD eerst dit `AGENTS.md` bestand voordat je bestanden gaat zoeken.
- Doorzoek nooit mappen die in `.aiexclude` staan.
- Ik geef opdrachten in gewone taal zonder bestandsnamen; zoek zelf gericht in de juiste map uit de plattegrond.
- Antwoord beknopt en pas code direct netjes toe.


