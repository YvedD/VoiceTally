# VT5 — To-Do Lijst

> **Gebruiksregels (belangrijk)**
> - **Alleen op expliciet verzoek:** Begin **nooit** uit eigen beweging aan items uit deze lijst. Lopende issues, bugfixes en features hebben altijd voorrang. Yves geeft zelf aan wanneer het lopende werk klaar is en vraagt zelf of er nog to-do's opgepakt moeten worden.
> - **Onderhoud:** Vul nieuwe ideeën of uitgestelde punten hieronder aan. Zodra een punt volledig is verwerkt en geverifieerd, vink het af (`[x]`), streep de titel door (`~~...~~`) en verplaats het naar **Afgewerkt**.

---

## 1. Openstaande To-Do's — Functioneel & UX

- [ ] **Android Back-knop (`<`) toestaan bij heropende historische VT5-tellingen (`TellingScherm`)**
  - Voer een aparte, strikte intent-vlag `EXTRA_ALLOW_BACK_TO_LIST` in (`RoomTellingReopenLauncher` + `TellingScherm`).
  - Zet `EXTRA_ALLOW_BACK_TO_LIST = true` **uitsluitend** vanuit Database Beheer (`DatabaseTellingLijstActiviteit` / `DatabaseTellingDetailActiviteit`) én alleen wanneer de telling in Room effectief historisch is (`geupload` of `edited`) — **nooit** voor actieve of hervatte veldtellingen (`actief`, `retry-needed` of nieuwe tellingen uit `MetadataScherm`).
  - Haal de voorbarige `TellingUploadFlags.markNotSent(...)` weg bij alleen-openen in `restorePendingTellingIfAvailable` (de vlag wordt al atomisch gezet zodra er daadwerkelijk iets wijzigt via `markHeaderEditedAndRecalculateCounts`).
  - Voer bij Back-exit eerst `flushSessionBuffersAndAwait(...)` uit en ruim `pref_telling_id`, `pref_online_id`, `pref_saved_envelope_json` en `active_telling.json` op als die naar deze telling verwijzen.
  - Geef vanuit `DatabaseTellingLijstActiviteit` `finishCurrent = false` mee zodat Back direct terugkeert naar het telling-selectiescherm (vanuit `DatabaseTellingDetailActiviteit` blijft `finishCurrent = true`).
  - *Nog te beslissen bij oppakken:* korte VT5 Glass bevestigingsdialoog vs. direct terug na flush + cleanup, en of `edited` vanuit Database Beheer ook Back mag toestaan.

- [ ] **Master/Client gegevensuitwisseling zonder hotspot met automatische selectie van de best werkende verbinding**
  - Systeem uitwerken waarbij meerdere tellers via Master/Client gegevens kunnen uitwisselen zónder handmatige hotspot, waarbij automatisch steeds de best werkende verbinding wordt gekozen.
  - *Aanknopingspunten bij oppakken:* onderzoeken van **Google Nearby Connections API (`Strategy.P2P_STAR`)** (kiest en upgradet automatisch tussen BLE/Bluetooth, Wi-Fi Direct en Wi-Fi Aware zonder handmatige hotspot) vs. native Android **Wi-Fi Direct / Wi-Fi Aware**, en aansluiting op bestaande `features/masterClient/` en `AUDIT_P2P_STRATEGY.md`.

---

## 2. Openstaande To-Do's — Code Hygiëne & Legacy Opruiming (niet-blokkerend)

- [ ] **ViewBinding-migratie oudere schermen (verwijderen `findViewById`)**
  - `HoofdActiviteit.kt`
  - `InstellingenScherm.kt`
  - `AliasBeheerScherm.kt`
  - `DatabaseSoortOverzichtActiviteit.kt`
- [ ] **Kleine lint- en dode-code opruimingen (gesignaleerd tijdens Blok A–E+)**
  - Ongebruikte import `com.yvesds.vt5.core.database.toServerEnvelope` verwijderen uit `TellingScherm.kt`.
  - Overbodige `!!` op `backupEnvelope` opruimen in `TellingRecoveryManager.kt`.
  - String-concatenatie waarschuwing voor `tvHeaderTitel.text` in `DatabaseTellingDetailActiviteit.kt` omzetten naar een string-resource met placeholder.
  - Beoordelen en eventueel opruimen van ongebruikte legacy-methodes:
    - `deleteWaarnemingFromRoom` in `HybridTellingRepository.kt`
    - `maybeShowPendingTellingDialog` en `showAiPrerequisiteWarning` in `HoofdActiviteit.kt`
    - `exportViewToImage` in `ChartExportHelper.kt`

---

## 3. Veldtest-checklist (telefoon & tablet `sw600dp`)

- [ ] Testtelling openen, bewerken, toevoegen en verwijderen in **Database Beheer** (zowel phone als tablet layout).
- [ ] Back-up herstelscan (`btnScanBackups`) en crash-/batterijherstel (`ACTION_BATTERY_LOW` / `onStop` flush) testen op een testtelling.
- [ ] Swipebare week- en meerjarengrafiek (`ViewPager2`) testen in **Database Beheer**: telpostfilter (incl. uitsluiting testpost `5177`), 3 checkboxes (incl. fel oranje `Vogels/u`), KPI-balk en PNG-export voor beide grafieken.
- [ ] Geïmporteerde/gearchiveerde telling controleren: 100% alleen-lezen, geen knop **Heropenen**, geen lokale mutatie mogelijk.
- [ ] Conflict- en multi-unfinished dialogen controleren (met 1 of meerdere niet-geüploade tellingen).

---

## 4. Afgewerkt (referentie)

- [x] ~~**Database Beheer overhaul (Blok A t/m E)**~~ — `@Upsert` i.p.v. `REPLACE` (CASCADE-verlies gefixt), atomaire mutaties & deletes, `TellingRecoveryManager`, ViewBinding/StateFlow/ListAdapter migratie van lijst-, detail- en record-editors, `DatabaseBeheerScherm` herstelscan + layout parity en opruimen 12 dode legacy bestanden.
- [x] ~~**Blok E+ Hardening**~~ — 100% read-only guards voor geïmporteerde/gearchiveerde tellingen op alle Room-schrijfmethodes en `RoomTellingReopenLauncher`, single-active/multi-unfinished afvang (incl. `HoofdActiviteit`), en unsaved-metadata guard bij **Sync** / **Heropenen**.
- [x] ~~**Meerjaren-grafiek (`ViewPager2` swipebaar) in `DatabaseBeheerScherm`**~~ — Doorlopende jaar-as, jaarbasis `Vogels/u` (fel oranje, onafhankelijke Y-schaling), KPI-balk, uitsluiting telpost `5177`, `aantal + aantalterug`, pill-tabs + swipe-dots en PNG-export (incl. VT5 Glass `DialogStyler` in `ChartExportHelper`).
