import java.util.Date
import java.util.Properties

fun String.asBuildConfigString(): String =
    "\"${replace("\\", "\\\\").replace("\"", "\\\"").replace("\r", "").replace("\n", "\\n")}\""

// Empty means "no override": debug builds then use the same production
// addresses (and fallback order) as release. See ProConfig.WORKER_BASE_URLS.
val debugWorkerBaseUrl = providers.gradleProperty("appauseDebugWorkerUrl").orNull
    ?: ""
val debugWorkerPublicKey = providers.gradleProperty("appauseDebugWorkerPublicKeyFile").orNull
    ?.let { file(it).readText() }
    ?: ""
val debugClockOffsetSeconds = providers.gradleProperty("appauseDebugClockOffsetSeconds").orNull
    ?.let { it.toLongOrNull() ?: error("appauseDebugClockOffsetSeconds must be an integer") }
    ?: 0L

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
}

// Tell Room's KSP processor where to write the schema JSON files
// (app/schemas/...) used by the official migration test framework.
ksp {
    arg("room.schemaLocation", layout.projectDirectory.dir("schemas").asFile.absolutePath)
}

// Load signing credentials from local.properties (never committed).
val localProps = Properties().apply {
    val localFile = rootProject.file("local.properties")
    if (localFile.exists()) {
        localFile.inputStream().use { load(it) }
    }
}

android {
    namespace = "com.appause.android"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.appause.android"
        minSdk = 26
        targetSdk = 35
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        versionCode = 105
        versionName = "0.5.53"
        // Baked at build time; lets a shared diagnostics report prove exactly
        // which APK is installed (used by the Diagnostics "build time" row).
        buildConfigField(
            "String",
            "BUILD_TIME",
            "\"${Date()}\""
        )
    }

    signingConfigs {
        // Optional override for the debug keystore location. Normally AGP uses
        // ~/.android/debug.keystore; pass -PappauseDebugKeystore=<path> when
        // that directory isn't writable (e.g. a restricted build sandbox).
        // Point it at a COPY of the usual debug.keystore so the signature stays
        // the same and existing debug installs can still be updated in place.
        providers.gradleProperty("appauseDebugKeystore").orNull?.let { path ->
            getByName("debug") {
                storeFile = file(path)
            }
        }

        create("release") {
            // Values come from local.properties, which is git-ignored.
            storeFile = file(localProps.getProperty("APPause_KEYSTORE_PATH", "release.keystore"))
            storePassword = localProps.getProperty("APPause_KEYSTORE_PASSWORD")
            keyAlias = localProps.getProperty("APPause_KEY_ALIAS")
            keyPassword = localProps.getProperty("APPause_KEY_PASSWORD")
        }
    }

    buildTypes {
        debug {
            // Use a separate applicationId so the debug build can be installed
            // SIDE-BY-SIDE with the release build (it will NOT overwrite it).
            // The accessibility service, DataStore, and app data are all scoped
            // to this id, so the two installs never clash.
            applicationIdSuffix = ".debug"
            // Distinct name so the app's own version string proves which build
            // is installed; the HIGHER versionCode (set in defaultConfig) makes
            // any stale old APK be rejected as a downgrade.
            versionNameSuffix = "-debug"
            isDebuggable = true
            val blockedActivities = providers.gradleProperty("appauseDebugBlockedActivities").orElse("").get()
            buildConfigField("String", "BILI_STORY_ACTIVITIES", blockedActivities.asBuildConfigString())
            buildConfigField("String", "DEBUG_WORKER_BASE_URL", debugWorkerBaseUrl.asBuildConfigString())
            buildConfigField("String", "DEBUG_SERVER_PUBLIC_KEY_PEM", debugWorkerPublicKey.asBuildConfigString())
            buildConfigField("Long", "DEBUG_TIME_OFFSET_MILLIS", "${debugClockOffsetSeconds * 1000L}L")
            // Debug build keeps AppLogger output (BuildConfig.DEBUG == true),
            // so interception is visible in logcat — this is the test build.
            // (BUILD_TIME is now defined in defaultConfig, so both debug and
            //  release diagnostics reports can prove which APK is installed.)
        }
        release {
            val blockedActivities = providers.gradleProperty("appauseLocalReleaseBlockedActivities").orElse("").get()
            buildConfigField("String", "BILI_STORY_ACTIVITIES", blockedActivities.asBuildConfigString())
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // Sign with the locally-stored release key (see signingConfigs above).
            signingConfig = signingConfigs.getByName("release")
            buildConfigField("String", "DEBUG_WORKER_BASE_URL", "\"\"")
            buildConfigField("String", "DEBUG_SERVER_PUBLIC_KEY_PEM", "\"\"")
            buildConfigField("Long", "DEBUG_TIME_OFFSET_MILLIS", "0L")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlin {
        jvmToolchain(17)
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        // Plain JVM unit tests can't call real android.* framework classes.
        // Return-default-values keeps android.util.Log calls (AppLogger) from
        // crashing in tests instead of throwing "not mocked".
        unitTests.isReturnDefaultValues = true
        // Robolectric needs the real Android resources (manifests, strings,
        // drawables) on the JVM classpath to instantiate a working Context.
        unitTests.isIncludeAndroidResources = true
    }

    sourceSets {
        // Room's exported schema JSONs (1.json/6.json) ship as app assets.
        // Robolectric unit tests read the SAME merged-asset dir as the APK
        // (test_config.properties → android_merged_assets), so there is no
        // way to expose them to tests while hiding them from the APK: an
        // ignoreAssetsPattern excluding *.json also strips them from unit
        // tests and breaks the migration test (the regression 37313ba hit).
        // The schemas are public in this MIT repo anyway (~10 KB, no secrets).
        getByName("main") {
            assets.srcDir("schemas")
        }
    }
}

dependencies {
    // AndroidX Core
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)

    // Compose
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.material.icons.extended)
    debugImplementation(libs.androidx.ui.tooling)

    // Navigation
    implementation(libs.androidx.navigation.compose)

    // Room
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    // DataStore
    implementation(libs.androidx.datastore.preferences)

    // Coroutines
    implementation(libs.kotlinx.coroutines.android)

    // Unit tests (app/src/test) — compiled and run only on the dev machine,
    // never included in debug or release APKs.
    testImplementation(libs.junit)
    testImplementation(libs.json)

    // Robolectric: runs Android-framework-dependent code (Context, DataStore,
    // Room) on the JVM so migration + ViewModel + ProState tests need no device.
    testImplementation(libs.robolectric)
    // AndroidX Test core — ApplicationProvider / InstrumentationRegistry for the
    // Robolectric-backed tests (not a transitive dep of Robolectric).
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.androidx.room.testing)
    // kotlinx-coroutines-test: deterministic coroutine testing for ViewModels
    // and the suspend ProState.redeemCode flow.
    testImplementation(libs.kotlinx.coroutines.test)

    // Instrumentation tests exercise the real Compose chooser on an emulator.
    androidTestImplementation(libs.androidx.test.core)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}
