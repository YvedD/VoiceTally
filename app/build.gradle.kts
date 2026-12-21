// app/build.gradle.kts
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.serialization") version "2.0.21"
    id("org.jetbrains.kotlin.kapt")
    id("kotlin-parcelize")
}

val versionPropertiesFile = rootProject.file("app/version.properties")
val versionProperties = Properties().apply {
    if (versionPropertiesFile.exists()) {
        versionPropertiesFile.inputStream().use { load(it) }
    }
}

fun parseSemver(version: String): Triple<Int, Int, Int> {
    val cleanVersion = version.substringBefore(" ").trim()
    val match = Regex("^(\\d+)\\.(\\d+)\\.(\\d+)$").matchEntire(cleanVersion)
        ?: error("VERSION_NAME moet semver zijn (x.y.z), maar kreeg: $version")
    return Triple(match.groupValues[1].toInt(), match.groupValues[2].toInt(), match.groupValues[3].toInt())
}

fun semverToVersionCode(version: String, buildNumber: Int = 0): Int {
    val (major, minor, patch) = parseSemver(version)
    return major * 10_000_000 + minor * 100_000 + patch * 1_000 + buildNumber
}

val baseVersionName =
    ((project.findProperty("VT_VERSION_NAME") as String?)
        ?: versionProperties.getProperty("VERSION_NAME")
        ?: "4.0.1").trim()

var currentBuildNumber =
    ((project.findProperty("VT_BUILD_NUMBER") as String?)?.toIntOrNull())
        ?: (versionProperties.getProperty("BUILD_NUMBER", "0").trim().toIntOrNull() ?: 0)

// Verhoog BUILD_NUMBER uitsluitend bij een echte Release-artifact build
// (bijv. assembleRelease, bundleRelease, packageRelease of Generate Signed APK/Bundle).
// Debug-builds (assembleDebug, compileDebugKotlin) en Gradle Sync verhogen BUILD_NUMBER niet.
val isReleaseArtifactBuild = gradle.startParameter.taskNames.any { rawTask ->
    val taskName = rawTask.substringAfterLast(':').lowercase()
    val isFullBuildTask = taskName == "assemble" || taskName == "bundle"
    val isNamedReleaseArtifact = taskName.contains("release") && (
        taskName.startsWith("assemble") ||
        taskName.startsWith("bundle") ||
        taskName.startsWith("package") ||
        taskName.startsWith("sign")
    )
    isFullBuildTask || isNamedReleaseArtifact
}

if (isReleaseArtifactBuild && project.findProperty("VT_BUILD_NUMBER") == null) {
    currentBuildNumber += 1
    versionProperties.setProperty("VERSION_NAME", baseVersionName)
    versionProperties.setProperty("BUILD_NUMBER", currentBuildNumber.toString())
    versionPropertiesFile.outputStream().use { out ->
        versionProperties.store(out, "VoiceTally app version")
    }
}

val resolvedVersionName = "$baseVersionName build $currentBuildNumber"
val resolvedVersionCode =
    (project.findProperty("VT_VERSION_CODE") as String?)?.toIntOrNull()
        ?: semverToVersionCode(baseVersionName, currentBuildNumber)

android {
    namespace = "com.yvesds.vt5"
    compileSdk = 35
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "com.yvesds.vt5"
        minSdk = 33
        targetSdk = 35
        versionCode = resolvedVersionCode
        versionName = resolvedVersionName
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        buildConfigField("String", "BASE_VERSION_NAME", "\"$baseVersionName\"")
        buildConfigField("int", "BUILD_NUMBER", currentBuildNumber.toString())

        // Beperk ABIs tot ARM (64-bit en 32-bit).
        // Dit verwijdert x86 en x86_64 native libs (voor emulators), wat de APK grootte
        // aanzienlijk verkleint.
        ndk {
            abiFilters.add("armeabi-v7a")
            abiFilters.add("arm64-v8a")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            // Enable minification and resource shrinking for debug builds as well
            // so that locally produced APKs are smaller when you need that.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
        compose = false
    }

    packaging {
        resources { excludes += "/META-INF/{AL2.0,LGPL2.1}" }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    // Geef de gegenereerde APK de naam: VT-AI.<versie> build <nummer>.apk
    applicationVariants.all {
        val variant = this
        variant.outputs
            .map { it as com.android.build.gradle.internal.api.BaseVariantOutputImpl }
            .forEach { output ->
                output.outputFileName = "VT-AI.${baseVersionName} build ${currentBuildNumber}.apk"
            }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.2")

    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation("androidx.recyclerview:recyclerview:1.3.2")

    // Flexbox voor wrap-content tiles in meerdere kolommen
    implementation("com.google.android.flexbox:flexbox:3.0.0")

    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")

    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-protobuf:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-cbor:1.7.3")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")

    // WorkManager
    implementation("androidx.work:work-runtime-ktx:2.8.1")

    // DataStore
    implementation("androidx.datastore:datastore-preferences:1.1.1")

    // Room Database
    val roomVersion = "2.8.4"
    implementation("androidx.room:room-runtime:$roomVersion")
    implementation("androidx.room:room-ktx:$roomVersion")
    implementation("androidx.room:room-paging:$roomVersion")
    kapt("androidx.room:room-compiler:$roomVersion")

    implementation("androidx.media:media:1.7.1")

    // Vico Charts
    implementation("com.patrykandpatrick.vico:core:2.0.0-beta.3")
    implementation("com.patrykandpatrick.vico:views:2.0.0-beta.3")
    // Paging 3 for incremental lists
    implementation("androidx.paging:paging-runtime-ktx:3.2.1")

    // Excel support (.xlsx) - Lightweight streaming reader
    implementation("org.dhatim:fastexcel-reader:0.18.0")
    implementation("stax:stax-api:1.0.1")

    // Kaart functionaliteit (OpenStreetMap)
    implementation("org.osmdroid:osmdroid-android:6.1.18")
}

// Tests uit
tasks.matching {
    it.name.startsWith("test", true) || it.name.startsWith("connectedAndroidTest", true)
}.configureEach { this.enabled = false }

tasks.register("printResolvedVersion") {
    group = "versioning"
    description = "Toont de versie die gebruikt wordt voor deze build."
    notCompatibleWithConfigurationCache("Leest script-variabelen voor versie-output")
    doLast {
        println("VT baseVersionName=$baseVersionName")
        println("VT buildNumber=$currentBuildNumber")
        println("VT versionName=$resolvedVersionName")
        println("VT versionCode=$resolvedVersionCode")
    }
}

tasks.register("bumpPatchVersion") {
    group = "versioning"
    description = "Verhoogt patch van app/version.properties (x.y.z -> x.y.(z+1)) en reset BUILD_NUMBER naar 0."
    notCompatibleWithConfigurationCache("Schrijft versiegegevens weg naar version.properties")
    doLast {
        val props = Properties().apply {
            if (versionPropertiesFile.exists()) {
                versionPropertiesFile.inputStream().use { load(it) }
            }
        }
        val current = props.getProperty("VERSION_NAME") ?: "4.0.1"
        val (major, minor, patch) = parseSemver(current)
        val next = "$major.$minor.${patch + 1}"
        props.setProperty("VERSION_NAME", next)
        props.setProperty("BUILD_NUMBER", "0")
        versionPropertiesFile.outputStream().use { out ->
            props.store(out, "VoiceTally app version")
        }
        println("VERSION_NAME bumped: $current -> $next (BUILD_NUMBER reset to 0)")
        println("Next derived VERSION_CODE (build 1): ${semverToVersionCode(next, 1)}")
    }
}

tasks.register("prepareRelease") {
    group = "versioning"
    description = "Verhoogt patchversie en bouwt daarna direct de app assemblies."
    notCompatibleWithConfigurationCache("Schrijft versiegegevens weg en start aansluitend een release build")
    dependsOn("bumpPatchVersion")
    finalizedBy("assemble")
}

// ============================================================================
// AUTOMATISCHE UPLOAD NAAR GITHUB RELEASE (VoiceTally-AI) NA RELEASE BUILD
// ============================================================================
val expectedApkFileName = "VT-AI.${baseVersionName} build ${currentBuildNumber}.apk"

tasks.register<Exec>("uploadApkNaarGitHub") {
    group = "publishing"
    description = "Uploadt de gebouwde release APK automatisch naar GitHub Release VoiceTally-AI"
    notCompatibleWithConfigurationCache("Gebruikt dynamische build-variabelen voor APK-upload")
    workingDir = rootDir

    commandLine(
        "powershell",
        "-ExecutionPolicy", "Bypass",
        "-File", "upload-release.ps1",
        "-ApkName", expectedApkFileName
    )
}

tasks.matching { it.name == "packageRelease" || it.name == "assembleRelease" }.configureEach {
    finalizedBy("uploadApkNaarGitHub")
}