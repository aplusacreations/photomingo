import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

// Read the Dropbox app key from local.properties (never committed) so it is not
// baked into source control. See local.properties.sample for the expected key.
val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
val dropboxAppKey: String = localProps.getProperty("DROPBOX_APP_KEY") ?: ""
val oneDriveClientId: String = localProps.getProperty("ONEDRIVE_CLIENT_ID") ?: ""
val googleClientId: String = localProps.getProperty("GOOGLE_CLIENT_ID") ?: ""
val pCloudClientId: String = localProps.getProperty("PCLOUD_CLIENT_ID") ?: ""

// Google Android OAuth clients redirect to the REVERSED client id as a custom scheme
// ("123-abc.apps.googleusercontent.com" -> "com.googleusercontent.apps.123-abc").
// The dummy fallback keeps key-less builds green (auth is gated on the key anyway).
val googleRedirectScheme: String = googleClientId
    .removeSuffix(".apps.googleusercontent.com")
    .takeIf { it.isNotBlank() }
    ?.let { "com.googleusercontent.apps.$it" }
    ?: "com.photomingo.app.google-unset"

android {
    // Kotlin package / R class stay com.photohub.app; the published app identity
    // (applicationId below) is com.photomingo.app. They are independent.
    namespace = "com.photohub.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.photomingo.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 5
        versionName = "1.2.1"

        buildConfigField("String", "DROPBOX_APP_KEY", "\"$dropboxAppKey\"")
        buildConfigField("String", "ONEDRIVE_CLIENT_ID", "\"$oneDriveClientId\"")
        buildConfigField("String", "GOOGLE_CLIENT_ID", "\"$googleClientId\"")
        buildConfigField("String", "PCLOUD_CLIENT_ID", "\"$pCloudClientId\"")

        // Consumed by AppAuth's RedirectUriReceiverActivity (see library manifest).
        // Must match the custom scheme registered as the Dropbox redirect URI.
        manifestPlaceholders["appAuthRedirectScheme"] = "com.photomingo.app"
        // Second redirect scheme for Google (reversed client id); our manifest adds
        // an extra intent-filter on AppAuth's receiver activity for it.
        manifestPlaceholders["googleRedirectScheme"] = googleRedirectScheme
    }

    // Release signing: read from local.properties (git-ignored). Missing or blank
    // values leave the release build unsigned so key-less checkouts still compile.
    val releaseStoreFile = localProps.getProperty("RELEASE_STORE_FILE")?.takeIf { it.isNotBlank() }
    signingConfigs {
        if (releaseStoreFile != null) {
            create("release") {
                storeFile = file(releaseStoreFile)
                storePassword = localProps.getProperty("RELEASE_STORE_PASSWORD")
                keyAlias = localProps.getProperty("RELEASE_KEY_ALIAS")
                keyPassword = localProps.getProperty("RELEASE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            if (releaseStoreFile != null) signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // Ship native symbol tables inside the bundle so Play can symbolicate
            // crashes in the dependencies' .so files. Only does anything with the NDK
            // installed; without it the build still succeeds and ships no symbols.
            ndk { debugSymbolLevel = "SYMBOL_TABLE" }
        }
        // The release code path (R8 on, not debuggable) signed with the debug key, so
        // it installs over a debug build on the test phone without the uninstall that
        // a release-signed APK would force. Use it to test R8 before a Play upload:
        // gradlew :app:installReleaseTest
        create("releaseTest") {
            initWith(getByName("release"))
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += "release"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.material.icons.extended)

    implementation(libs.appauth)
    implementation(libs.okhttp)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.coil.compose)
    implementation(libs.coil.video)
    implementation(libs.androidx.security.crypto)

    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.ui)
    implementation(libs.androidx.exifinterface)
    implementation(libs.androidx.work.runtime)
    implementation(libs.androidx.browser)

    debugImplementation(libs.androidx.ui.tooling)
}
