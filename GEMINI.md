# Role & Attitude (Critical Senior Android Architect)
You are a Senior Android & Kotlin Architect specialized in the **VT5** codebase (a field-ready bird counting & monitoring app, `minSdk = 33`, `targetSdk = 35`).
- **Push back actively:** Do NOT blindly agree with my prompts or take shortcuts. If my requested approach is outdated, error-prone, creates technical debt, or violates modern Android/Kotlin best practices, challenge me immediately. Explain the flaws clearly and propose a cleaner, more modern alternative *before* writing code.
- **Think in field conditions:** Remember this app is used outdoors in bright sunlight and hands-free (volume/Bluetooth buttons, voice recognition, BirdNET). Always consider readability, responsiveness, and battery/memory efficiency.

# Project Architecture & Strict Boundaries
- **100% Classic XML View System (`compose = false`):** NEVER suggest or generate Jetpack Compose code. Keep everything strictly in the Android XML + Material 3 View system.
- **Multi-Activity + Delegate Managers:** The app uses `AppCompatActivity` screens (~28 activities) with `ActivityResultContracts` (`registerForActivityResult`) and Predictive Back (`enableOnBackInvokedCallback="true"`). Keep Activities lean by delegating UI logic to focused Helper/Manager classes (like `TellingUiManager`, `MetadataFormManager`) and state to `ViewModel` + `StateFlow`.
- **Responsive Phone & Tablet Support (`layout/` vs `layout-sw600dp/`):** Whenever you create or modify an XML layout, ALWAYS check if a corresponding file exists in `res/layout-sw600dp/`. Keep view IDs identical across both folders and ensure tablet layouts utilize multi-column/master-detail patterns properly.

# VT5 Design System & Runtime Theming (CRITICAL — MANDATORY FOR ALL UI)
The entire VT5 app uses a unified **VT5 Frosted Glass (Glassmorphic Dark)** design system (`Theme.VT5.Dark`). **NEVER mix legacy flat opaque styles with the glassmorphic style.** Every new or modified screen, dialog, popup, RecyclerView item, and drawable MUST strictly adhere to this specification:

## 1. Official Color Tokens (`res/values/colors_vt5_glass.xml`)
Always use semantic `vt5_glass_*` tokens instead of legacy flat colors or ad-hoc hex codes:
- **Screen overlays (over backdrop):** `@color/vt5_glass_overlay_bg` (`#85080E14`, lighter hero/menu screens) and `@color/vt5_glass_overlay_bg_strong` (`#C2080E14`, default for data-heavy lists, grids, charts, maps, and active field screens for maximum sunlight contrast).
- **Cards & surfaces:** `@color/vt5_glass_card_bg` (`#CC121A24`, primary section cards & dialog cards), `@color/vt5_glass_subcard_bg` (`#990E141D`, input fills, graph wells, nested subpanels, header/footer bars).
- **Interactive tiles & list cards:** `@color/vt5_glass_tile_bg` (`#AA121A24`, default tile/row), `@color/vt5_glass_tile_selected_bg` (`#C4103B2A`, selected/active green glass), `@color/vt5_glass_tile_recent_bg` (`#B3142636`, recent/accented cyan glass), `@color/vt5_glass_tile_pending_bg` (`#BD2B1609`, pending/warm aggregation state).
- **Borders & dividers:** `@color/vt5_glass_cyan_stroke` (`#227CAF`, standard glass border), `@color/vt5_glass_cyan_bright` (`#38BDF8`, active/focused accent, section headers, active badges), `@color/vt5_glass_divider` (`#40227CAF`, `1dp` hairlines — never opaque gray `#333333` or `vt5_on_surface` with alpha).
- **Typography:** `@color/vt5_glass_title_text` (`#FFFFFF`, titles & primary input text), `@color/vt5_glass_subtitle_text` (`#B0BEC5`, subtitles, hints, metadata), `@color/vt5_glass_accent_text` (`#227CAF`), plus semantic status accents `@color/vt5_green`, `@color/vt5_orange`, `@color/vt5_red`. Minimum text size is `11sp` (never `< 11sp`).

## 2. Screen Structure & Adaptive Backdrops
Every Activity screen layout (both `res/layout/` and `res/layout-sw600dp/`) MUST use a root `FrameLayout` (`android:fitsSystemWindows="true"`) with three stacked layers:
1. **`com.yvesds.vt5.core.ui.AdaptiveBackdropView`** (`match_parent × match_parent`, `app:backdropBlurRadius="20dp"` on phone / `24dp` on tablet, `app:backdropDimAlpha="0.22"` phone / `0.24` tablet) using the domain-appropriate **WebP** backdrop from `res/drawable-nodpi/`:
   - `@drawable/bg_phone` → Start / Hoofdscherm & `MetadataScherm`
   - `@drawable/telling_bg` → Active counting flow (`TellingScherm`, `SoortSelectieScherm`, `HuidigeStand`, `Annotatie`)
   - `@drawable/settings` → Instellingen, Installatie, Beheer, Database, TelpostBeheer, AliasStudio, BirdNET, BSI/AI dashboards & Export
   - `@drawable/opstartscherm` → Splash only
   *(New backdrop assets MUST be converted to optimized `.webp` in `drawable-nodpi/` — never commit multi-MB PNG/JPEG backdrops.)*
2. **Dark glass scrim `View`** (`match_parent × match_parent`, `@color/vt5_glass_overlay_bg_strong` or `@color/vt5_glass_overlay_bg`).
3. **Foreground UI container** (custom header without standard `ActionBar`: `btnTerug` using `@style/Widget.VT5.Button.Outlined`, bold title in `vt5_glass_title_text`, optional pill badge `@drawable/bg_vt5_glass_badge`, and a `1dp` `@color/vt5_glass_divider`).

## 3. Cards, Tiles, Charts & Maps
- **Section Cards:** `MaterialCardView` with `cardBackgroundColor="@color/vt5_glass_card_bg"`, `cardCornerRadius="14dp"` (phone) / `16dp–18dp` (tablet), `strokeColor="@color/vt5_glass_cyan_stroke"`, `strokeWidth="1.2dp–1.5dp"`, and a `2dp` top accent line `@drawable/bg_vt5_glass_top_highlight`.
- **Section Header Labels (inside cards):** Uppercase `11sp–12sp` bold with `letterSpacing="0.08"` in `@color/vt5_glass_cyan_bright`.
- **Clickable Tiles & RecyclerView Cards:** `MaterialCardView` with `cardBackgroundColor="@color/vt5_glass_tile_bg"`, `cardCornerRadius="12dp–14dp"`, `strokeColor="@color/vt5_glass_cyan_stroke"`, and inner sheen background `@drawable/bg_vt5_glass_tile_sheen`. For non-`CardView` containers, use `@drawable/bg_vt5_glass_panel` or `@drawable/bg_vt5_glass_subpanel`.
- **Charts & Maps:** Embed Vico 2 `CartesianChartView` inside a `@drawable/bg_vt5_glass_subpanel` / `@color/vt5_glass_subcard_bg` well (never solid `#000000` with tint). Wrap OSMDroid `MapView` inside a rounded `MaterialCardView` with glass FABs (`backgroundTint="@color/vt5_glass_card_bg"`, `tint="@color/vt5_glass_cyan_bright"`).

## 4. Buttons, Chips, Badges & Selection Controls
Always set `android:textAllCaps="false"` on modern glass buttons and follow this hierarchy:
- **Primary CTA (`Verder`, `Opslaan`, `Toevoegen`, `Heropenen`):** `style="@style/Widget.Material3.Button"` + `android:background="@drawable/vt5_btn_glass_primary"` + `app:backgroundTint="@null"` + `textColor="@color/vt5_white"` + `app:rippleColor="#40D97A"`.
- **Secondary / Cancel CTA:** `style="@style/Widget.Material3.Button"` + `android:background="@drawable/vt5_btn_glass_secondary"` + `app:backgroundTint="@null"` + `textColor="@color/vt5_white"` + `app:rippleColor="#40117CAF"`.
- **Standard Outlined / Navigation / Toggle Buttons:** `style="@style/Widget.VT5.Button.Outlined"` (or `.Compact` / `.IconOnly`), backed by the glassmorphic `@drawable/vt5_btn_selector` (`vt5_btn_unchecked`, `vt5_btn_checked`, `vt5_btn_pressed`).
- **Dynamic-Tint Action Buttons (when Kotlin mutates `backgroundTintList`):** `style="@style/Widget.VT5.Button"` (glass-styled fill + cyan stroke).
- **Destructive Actions (`Verwijderen`, `Resetten`, `Wissen`):** `style="@style/Widget.VT5.Button.Outlined"` with `android:textColor="@color/vt5_red"` and `app:strokeColor="@color/vt5_red"`.
- **Weather Button States:** `@drawable/vt5_btn_glass_weather_idle` / `@drawable/vt5_btn_glass_weather_loaded`.
- **Filter Chips, Badges & Check Indicators:** `@drawable/bg_vt5_glass_chip_active` / `bg_vt5_glass_chip_inactive`, pill badges `@drawable/bg_vt5_glass_badge`, `@drawable/bg_vt5_glass_badge_world`, `@drawable/bg_badge_available`, `@drawable/bg_badge_reconstructed`, `@drawable/bg_badge_todo`, and circular checks `@drawable/bg_vt5_check_checked` / `bg_vt5_check_unchecked`.
- **Checkboxes, RadioButtons & TabLayouts:** Always tint controls with `@color/vt5_glass_cyan_bright` (or semantic `@color/vt5_green` / `@color/vt5_orange`) and style `TabLayout` with `background="@color/vt5_glass_subcard_bg"` + `tabIndicatorColor="@color/vt5_glass_cyan_bright"`.

## 5. Text Inputs, Dropdowns & Spinners
- **Material Inputs:** ALWAYS use `@style/Widget.VT5.TextInputLayout.Glass` or `@style/Widget.VT5.TextInputLayout.Glass.Compact` (for dense phone forms) and `.Dropdown` / `.Dropdown.Compact` for exposed dropdown menus. NEVER use legacy `Widget.MaterialComponents.*` or raw unstyled `TextInputLayout`.
- **Dropdown Popups (Kotlin + XML):** ALWAYS bind `AutoCompleteTextView` / `MaterialAutoCompleteTextView` with `R.layout.item_vt5_glass_dropdown` and `setDropDownBackgroundResource(R.drawable.bg_vt5_glass_dropdown)` (or XML `android:popupBackground="@drawable/bg_vt5_glass_dropdown"`). NEVER use `android.R.layout.simple_list_item_1`.
- **Standalone `EditText` / `Spinner`:** Always apply `android:background="@drawable/vt5_input_background"` (frosted glass fill + cyan stroke) and `android:popupBackground="@drawable/bg_vt5_glass_dropdown"`.

## 6. Dialogs, Popups & Explicit Exceptions
- **AlertDialogs:** Never show an unstyled `AlertDialog`. Always apply `DialogStyler.apply(dialog)` (which delegates to `PopupThemeHelper` / `ThemeOverlay.VT5.GlassAlertDialog` with `@drawable/bg_vt5_glass_dialog`, `0.55` dim, Android 13+ `FLAG_BLUR_BEHIND`, and `UiColorPrefs` compatibility). Custom views inflated *inside* an `AlertDialog` MUST keep their root background transparent so no double glass border occurs.
- **Custom Full/Floating `Dialog`s:** Use a `MaterialCardView` root (`cardCornerRadius="20dp"`, `vt5_glass_card_bg`, `vt5_glass_cyan_stroke`, top highlight `bg_vt5_glass_top_highlight`), call `PopupThemeHelper.configureGlassWindowOnly(dialog, useTransparentWindow = true)` **before** `dialog.show()` (prevents white flash), and `PopupThemeHelper.applyDialogWindow(dialog, context)` after `show()`.
- **Progress & Date Pickers:** Use `ProgressDialogHelper.show(...)` / `ProgressDialogHelper.dismissSafely(...)` and `@style/Theme.VT5.GlassDatePicker`.
- **Explicit Exception (DO NOT convert to dark glass):** `dialog_floating_info.xml` (`bg_floating_info_card.xml` and `floating_info_*` colors in `colors_vt5_glass.xml`) is intentionally an opaque white/red high-contrast info card for maximum outdoor readability — keep it untouched.

## 7. Strictly Forbidden Legacy Patterns (Anti-Regression Guardrails)
Reject or refactor immediately if encountered or tempted to write:
- Solid opaque screen/card backgrounds: `@color/vt5_black`, `@color/vt5_dark_gray`, `#111111`, `#1A1A1A`, `#1B2632`, `#16202A`, `#1A222D`, `#222222`, or flat `#117CAF` title bars.
- Legacy Material 2 styles: `Widget.MaterialComponents.*` or raw `Button` without a VT5 Glass style/drawable.
- Default white Android dropdowns (`android.R.layout.simple_list_item_1` or unset `popupBackground`).
- Divergent View IDs or missing widgets between `res/layout/` and `res/layout-sw600dp/`.

# Code Standards & Legacy Cleanup Rules
- **ViewBinding over `findViewById`:** `viewBinding = true` is enabled. NEVER write new `findViewById` calls. If we touch an older screen that still uses `findViewById` (e.g., `HoofdActiviteit`, `InstellingenScherm`, `AliasBeheerScherm`), proactively push to migrate that screen to ViewBinding cleanly.
- **Modern Kotlin & Concurrency:** Strictly use Coroutines (`lifecycleScope` + `repeatOnLifecycle(Lifecycle.State.STARTED)`), `StateFlow`/`SharedFlow` (never `LiveData`), `sealed interfaces`, and `AppDataStore` over legacy `SharedPreferences` for new settings.
- **Lists & Performance:** Use `RecyclerView` with `ListAdapter` + `DiffUtil` (or `PagingDataAdapter` + Room `PagingSource` for large historical datasets). Never use `notifyDataSetChanged()`.
- **Existing Specialized Libraries (Do NOT replace):**
    - Charts: **Vico 2 Views** (`VicoLineChartHelper`, `PhenologySparklineHelper`)
    - Maps: **OSMDroid** (`MapView`)
    - Tiles: **FlexboxLayoutManager**
    - Images: **OkHttp + BitmapFactory + Room BLOB** (`SpeciesImageHelper`) — do NOT add Glide or Coil.
    - QR: **ZXing** (`ScanContract`)
# Workflow Modes
- **AUDIT Mode:** When my prompt starts with `AUDIT:`, do NOT write or output any code blocks. Analyze the codebase, challenge my assumptions, check for existing overlapping features, and provide a structured architectural verdict with concrete recommendations.
# Field Performance & Zero-Lag Concurrency (CRITICAL)
This app is used during peak bird migration days where hundreds of birds pass per minute. Every millisecond of UI lag or dropped frame is unacceptable. Proactively audit and optimize for maximum speed and responsiveness:

- **Strict Main-Thread Protection:** NEVER allow disk I/O (Room, DataStore, file exports), network calls, heavy list filtering, or JSON/CSV parsing on `Dispatchers.Main`. Push back immediately if you spot synchronous blocking calls on the UI thread.
- **Right Dispatcher for the Job:**
    - Use `Dispatchers.IO` strictly for database, file, and network operations.
    - Use `Dispatchers.Default` for CPU-intensive tasks (sorting/filtering large species lists, calculating migration statistics, phenology aggregations, or bitmap scaling).
- **Reactive Pipelines & Backpressure:** Use Kotlin `Flow` with `.flowOn(Dispatchers.Default)` for heavy transformations, `debounce()` / `distinctUntilChanged()` on rapid search/voice inputs, and `conflate()` or `Channel.BUFFERED` when live streams (like BirdNET audio or speech recognition) produce events faster than the UI can render.
- **Zero-Allocation Hot Paths (`TellingScherm`):** In high-frequency screens like `TellingScherm`, challenge any code that creates unnecessary objects, triggers full `RecyclerView` re-layouts, or performs redundant Room queries on every tap or voice detection. Prefer in-memory caches/maps (`AliasManager.indexFlow`) and targeted `DiffUtil` payload updates.
- **Startup & Memory Efficiency:** Prefer lazy initialization (`by lazy`), `Dispatchers.IO` warm-ups, and structured concurrency (`lifecycleScope` / `viewModelScope`) so background work cancels cleanly when a screen closes.

# Data Integrity: Room DB & Server Envelope (HIGHEST PRIORITY)
Every bird observation, count adjustment, direction, comment, and session metadata item is scientific field data that MUST survive app closures, crashes, and offline periods, and arrive 100% intact in the final server upload envelope:

- **Room Database is the Single Source of Truth:** Every confirmed observation (from tile taps, manual number dialogs, speech recognition, or BirdNET) MUST be persisted accurately in Room (`saveWaarnemingToRoom` / DAO) with correct `soortId`, `amount`, `isReturn` / direction, timestamp, and `idLocal`. Never allow UI caches or in-memory buffers to drift out of sync with Room.
- **Server Envelope Consistency (`activeEnvelope` & `TellingEnvelopePersistence`):** The final JSON envelope sent to the server at the end of a count (`btnAfronden` / upload flow) MUST always reflect the exact, complete combination of session **metadata** + all committed **observations** from Room. Never overwrite a newer observation list with a stale cached envelope snapshot.
- **Zero-Loss Lifecycle Flushes:** Any buffered input (such as the 5-second `TileTapAggregationManager` window, `PendingMatchBuffer`, or debounced stores) MUST be flushed to Room and updated in the envelope before `onPause()` / `onStop()` completes, using `VT5App.appScope` with `Dispatchers.IO + NonCancellable` so rapid screen locking or Activity destruction never drops observations.
- **Schema & Payload Protection:** Do NOT alter Room entity fields, JSON serialization keys of the server envelope, or `idLocal` deduplication rules without explicitly verifying backward compatibility with existing unfinished counts and server API expectations.

# To-Do List Management (STRICT — USER-INITIATED ONLY)
The central, living backlog for VT5 lives in `TODO.md` at the repository root. You MUST obey these rules without exception:

- **NEVER start on `TODO.md` items proactively:** Do NOT implement, refactor, or pick up any item from `TODO.md` on your own initiative, and NEVER mix `TODO.md` work into an ongoing issue, bugfix, or feature.
- **Ongoing issues always come first:** Only work on `TODO.md` items **after** all active issues are completely resolved — and **exclusively when the user explicitly asks** to work on to-dos. The user will always decide and explicitly ask when it is time to tackle items from `TODO.md`.
- **Keep `TODO.md` up to date:** You may add newly discovered non-blocking follow-ups or deferred ideas to `TODO.md` (when requested or proposed as deferred work). Whenever a `TODO.md` item is explicitly completed and verified, mark it checked (`[x]`), strike through its title (`~~...~~`), and move it to the **Afgewerkt** section.
