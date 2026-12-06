import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.ksp)
    alias(libs.plugins.secrets)
}

fun envOrEmpty(name: String): String = System.getenv(name) ?: ""
fun envOrDefault(name: String, defaultValue: String): String = System.getenv(name) ?: defaultValue
fun ensureScheme(url: String): String =
    if (url.isBlank() || url.startsWith("http://") || url.startsWith("https://")) url
    else "https://$url"
fun ensureTrailingSlash(url: String): String {
    val withScheme = ensureScheme(url)
    return if (withScheme.endsWith("/")) withScheme else "$withScheme/"
}
fun gradleProp(name: String): String = (project.findProperty(name) as String?) ?: ""

// Hosts for the side-by-side "devServer" app (assembleDevServer). They are kept
// OUT of this file on purpose: the pre-push guard refuses any dev host in the
// committed app config, so a normal/release build can never ship pointing at dev.
// Put them in the gitignored local.properties of the machine that builds it:
//   mconnect.dev.baseUrl=...      (Convex HTTP, with trailing slash)
//   mconnect.dev.appUrl=...       (web app, with trailing slash)
//   mconnect.dev.storageUrl=...   (storage host, with trailing slash)
//   mconnect.dev.telecallerUrl=...(telecaller-core, no trailing slash)
// or the env vars MCONNECT_DEV_BASE_URL / _APP_URL / _STORAGE_URL / _TELECALLER_URL.
// Only the devServer build reads these; debug/release/lensTest are unaffected.
val localProperties: Properties = Properties().apply {
    rootProject.file("local.properties").takeIf { it.isFile }?.inputStream()?.use { load(it) }
}
fun devServerHost(property: String, env: String): String =
    System.getenv(env)?.trim()?.takeIf { it.isNotEmpty() }
        ?: localProperties.getProperty(property)?.trim().orEmpty()
val devServerHosts: Map<String, String> = linkedMapOf(
    "BASE_URL" to devServerHost("mconnect.dev.baseUrl", "MCONNECT_DEV_BASE_URL"),
    "APP_URL" to devServerHost("mconnect.dev.appUrl", "MCONNECT_DEV_APP_URL"),
    "STORAGE_BASE_URL" to devServerHost("mconnect.dev.storageUrl", "MCONNECT_DEV_STORAGE_URL"),
    "TELECALLER_CORE_URL" to devServerHost("mconnect.dev.telecallerUrl", "MCONNECT_DEV_TELECALLER_URL"),
)
val missingDevServerHosts: List<String> = devServerHosts.filterValues { it.isBlank() }.keys.toList()

// Firebase client config resolution.
//
// The app initialises Firebase programmatically from BuildConfig (see
// PushTokenManager.ensureFirebaseInitialized). Release CI supplies these via
// env vars, but a plain `./gradlew assembleDebug` on a dev machine leaves them
// blank — which silently disables push entirely (no token is ever registered,
// so NO notification of any kind can arrive). To make debug builds "just work",
// fall back to the standard google-services.json (drop your Firebase Android
// config into app/google-services.json — it holds only non-secret client keys
// that already ship inside every APK). Env vars still win when present.
val googleServicesJson: Map<String, String> = run {
    val f = project.file("google-services.json")
    if (!f.exists()) return@run emptyMap()
    runCatching {
        @Suppress("UNCHECKED_CAST")
        val root = groovy.json.JsonSlurper().parse(f) as Map<String, Any?>
        val projectInfo = root["project_info"] as? Map<String, Any?> ?: emptyMap()
        val client = (root["client"] as? List<Map<String, Any?>>)?.firstOrNull() ?: emptyMap()
        val clientInfo = client["client_info"] as? Map<String, Any?> ?: emptyMap()
        val apiKey = (client["api_key"] as? List<Map<String, Any?>>)
            ?.firstOrNull()?.get("current_key") as? String
        mapOf(
            "FIREBASE_APPLICATION_ID" to (clientInfo["mobilesdk_app_id"] as? String ?: ""),
            "FIREBASE_PROJECT_ID" to (projectInfo["project_id"] as? String ?: ""),
            "FIREBASE_API_KEY" to (apiKey ?: ""),
            "FIREBASE_GCM_SENDER_ID" to (projectInfo["project_number"] as? String ?: ""),
            "FIREBASE_STORAGE_BUCKET" to (projectInfo["storage_bucket"] as? String ?: ""),
        )
    }.getOrDefault(emptyMap())
}
fun firebaseConfig(name: String): String =
    System.getenv(name)?.takeIf { it.isNotBlank() }
        ?: googleServicesJson[name]
        ?: ""

val requiredFirebaseConfig = listOf(
    "FIREBASE_APPLICATION_ID",
    "FIREBASE_PROJECT_ID",
    "FIREBASE_API_KEY",
    "FIREBASE_GCM_SENDER_ID",
)
val missingFirebaseConfig = requiredFirebaseConfig.filter { firebaseConfig(it).isBlank() }

// The Maps key comes from secrets.properties (gitignored). A machine without it
// silently falls back to local.defaults.properties = DEFAULT_API_KEY, which
// builds fine and ships a blank map. Read it here so release builds can refuse.
val releaseMapsApiKey: String = rootProject.file("secrets.properties").let { file ->
    if (!file.exists()) "" else Properties()
        .apply { file.inputStream().use { load(it) } }
        .getProperty("MAPS_API_KEY")
        .orEmpty()
        .trim()
}

// Point the Android client at the same Convex deployment the web admin uses.
// Build-time overrides still apply (env NEXT_PUBLIC_CONVEX_SITE_URL or
// MCONNECT_BASE_URL), so a release pipeline can swap in the prod URL without
// touching this file.
val defaultBaseUrl = ensureTrailingSlash(
    envOrDefault("NEXT_PUBLIC_CONVEX_SITE_URL", "https://api-mfpl.theairix.com/")
)
val baseUrl = ensureTrailingSlash(
    envOrDefault("MCONNECT_BASE_URL", defaultBaseUrl)
)
val defaultAppUrl = ensureTrailingSlash(
    envOrDefault("NEXT_PUBLIC_APP_URL", "https://mg.theairix.com/")
)
val appUrl = ensureTrailingSlash(
    envOrDefault("MCONNECT_APP_URL", defaultAppUrl)
)
val storageBaseUrl = ensureTrailingSlash(
    envOrDefault("MFPL_API_BASE_URL", "https://mg.theairix.com/")
)
val storageUploadsEnabled = envOrDefault("MFPL_STORAGE_UPLOADS_ENABLED", "true")
    .equals("true", ignoreCase = true)
val storageMaxFileBytes = envOrDefault("MFPL_STORAGE_MAX_FILE_BYTES", "104857600")
    .toLongOrNull()
    ?.coerceAtLeast(1L)
    ?: 104857600L

android {
    namespace = "com.manjugroups.m_connect"
    compileSdk {
        version = release(36) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        applicationId = "com.manjugroups.mconnect"
        minSdk = 24
        targetSdk = 36
        versionCode = 111
        versionName = "1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        buildConfigField("String", "BASE_URL", "\"${baseUrl}\"")
        // telecaller-core. Prod by default; the devServer build points at dev.
        buildConfigField("String", "TELECALLER_CORE_URL", "\"https://api-telecaller.theairix.com\"")
        buildConfigField("String", "APP_URL", "\"${appUrl}\"")
        buildConfigField("String", "STORAGE_BASE_URL", "\"${storageBaseUrl}\"")
        buildConfigField("boolean", "STORAGE_UPLOADS_ENABLED", storageUploadsEnabled.toString())
        buildConfigField("long", "STORAGE_MAX_FILE_BYTES", "${storageMaxFileBytes}L")
        buildConfigField("String", "FIREBASE_APPLICATION_ID", "\"${firebaseConfig("FIREBASE_APPLICATION_ID")}\"")
        buildConfigField("String", "FIREBASE_PROJECT_ID", "\"${firebaseConfig("FIREBASE_PROJECT_ID")}\"")
        buildConfigField("String", "FIREBASE_API_KEY", "\"${firebaseConfig("FIREBASE_API_KEY")}\"")
        buildConfigField("String", "FIREBASE_GCM_SENDER_ID", "\"${firebaseConfig("FIREBASE_GCM_SENDER_ID")}\"")
        buildConfigField("String", "FIREBASE_STORAGE_BUCKET", "\"${firebaseConfig("FIREBASE_STORAGE_BUCKET")}\"")
    }

    buildTypes {
        // Side-by-side "Lens Test" app (assembleLensTest): opens straight into
        // the Lens capture in dry-run mode (no login, no upload) so capture can
        // be checked on a phone that has the Play build. Own package, own launcher.
        // Side-by-side "devServer" app (assembleDevServer): the debug app
        // pointed at the DEV servers, so new features can be tried on a phone
        // without touching prod data. Own package (.dev), installs next to the
        // prod app. Prod/debug/release builds are unchanged. The dev hosts come
        // from local.properties / env (see devServerHosts above), never this file.
        create("devServer") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".dev"
            versionNameSuffix = "-dev"
            matchingFallbacks += listOf("debug")
            devServerHosts.forEach { (field, url) ->
                buildConfigField("String", field, "\"$url\"")
            }
        }
        create("lensTest") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".lenstest"
            versionNameSuffix = "-lenstest"
            matchingFallbacks += listOf("debug")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlin {
        jvmToolchain(11)
    }
    buildFeatures {
        viewBinding = true
        buildConfig = true
    }
}

// Incoming Modern Dialer calls depend on FCM. Keep debug builds available for
// local UI work, but never produce a release that cannot receive call pushes.
tasks.configureEach {
    if (name == "preReleaseBuild") {
        doFirst {
            check(missingFirebaseConfig.isEmpty()) {
                "Missing Firebase client config: ${missingFirebaseConfig.joinToString()}. " +
                    "Provide environment variables or app/google-services.json."
            }
            check(releaseMapsApiKey.isNotEmpty() && releaseMapsApiKey != "DEFAULT_API_KEY") {
                "Missing Google Maps key: add MAPS_API_KEY=<Android-restricted key> to " +
                    "secrets.properties in the project root, or every map in this build is blank."
            }
        }
    }
    // The devServer app needs its dev hosts from local.properties / env. Fail
    // clearly here instead of building an app with blank server URLs. This runs
    // only when the devServer variant is actually built.
    if (name == "preDevServerBuild") {
        doFirst {
            check(missingDevServerHosts.isEmpty()) {
                "devServer build needs its dev hosts (${missingDevServerHosts.joinToString()}): add " +
                    "mconnect.dev.baseUrl / appUrl / storageUrl / telecallerUrl to local.properties " +
                    "(gitignored) or set the MCONNECT_DEV_* env vars. See devServerHosts in app/build.gradle.kts."
            }
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.constraintlayout)
    implementation(libs.lifecycle.viewmodel)
    implementation(libs.lifecycle.runtime)
    implementation(libs.retrofit)
    implementation(libs.retrofit.gson)
    implementation(libs.okhttp.logging)
    implementation(libs.coroutines.android)
    implementation(libs.coroutines.play.services)
    implementation(libs.security.crypto)
    implementation(libs.activity.ktx)
    implementation(libs.fragment.ktx)
    implementation(libs.swiperefresh)
    implementation(platform(libs.firebase.bom))
    implementation(libs.firebase.messaging)
    // GeoTrack dependencies
    implementation(libs.play.services.location)
    implementation(libs.play.services.maps)
    implementation(libs.play.services.auth.api.phone)
    // Phone Number Hint: the sign-in phone field offers the SIM's own number.
    implementation(libs.play.services.auth)
    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    implementation(libs.workmanager)
    implementation(libs.coil)
    implementation(libs.coil.video)
    implementation(libs.coil.gif)
    implementation(libs.emoji2.emojipicker)
    implementation("androidx.media3:media3-exoplayer:1.6.0")
    implementation("androidx.media3:media3-ui:1.6.0")
    // CameraX dependencies
    implementation(libs.camerax.core)
    implementation(libs.camerax.camera2)
    implementation(libs.camerax.lifecycle)
    implementation(libs.camerax.view)
    implementation(libs.camerax.video)
    // Google Play In-App Updates
    implementation(libs.app.update)
    implementation(libs.app.update.ktx)
    // ML Kit barcode scanning — powers the Front Desk QR scanner.
    implementation(libs.mlkit.barcode.scanning)
    implementation(libs.mlkit.face.detection)
    // Full Loan Desk scanner UI: edge detection, crop, filters, page review,
    // reordering and native multi-page PDF output.
    implementation(libs.mlkit.document.scanner)

    ksp(libs.room.compiler)
    testImplementation(libs.junit)
    testImplementation(libs.coroutines.test)
    // Local HTTP server for verifying the offline response cache.
    testImplementation(libs.okhttp.mockwebserver)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}

// Google Maps key (Maps SDK for Android). Google's Secrets Gradle Plugin reads
// MAPS_API_KEY from secrets.properties (gitignored, one per machine/CI) and
// falls back to local.defaults.properties (committed placeholder). It becomes
// the ${MAPS_API_KEY} manifest placeholder. Only an Android-restricted key
// (package com.manjugroups.mconnect + SHA-1) works here: a website-restricted
// web/backend key or an iOS key fails with "Authorization failure".
secrets {
    propertiesFileName = "secrets.properties"
    defaultPropertiesFileName = "local.defaults.properties"
}
