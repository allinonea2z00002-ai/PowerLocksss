plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

import java.util.Base64

// The debug key is committed as base64 text (debug.keystore.b64) because the
// push tooling only handles text files. Decode it to debug.keystore at
// configuration time so the signing config below always finds it. Without a
// fixed key, every CI build is signed with a fresh random key, Android
// refuses to update the app, and the user must uninstall first — which wipes
// all settings every time.
// NOTE: the import above is required — a fully-qualified java.util.Base64
// fails in Kotlin DSL scripts because `java` resolves to the Java plugin
// extension accessor instead of the java package ("Unresolved reference:
// util", run 21).
run {
    val ksFile = file("debug.keystore")
    val b64File = file("debug.keystore.b64")
    if (!ksFile.exists() && b64File.exists()) {
        ksFile.writeBytes(Base64.getDecoder().decode(b64File.readText().trim()))
    }
}

android {
    namespace = "com.powerlock.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.powerlock.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 173
        versionName = "Build 252" // keep in sync with Extra.BUILD_ID
    }

    signingConfigs {
        // Fixed debug key (decoded from debug.keystore.b64 above).
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
            storeType = "PKCS12"
        }
    }

    buildTypes {
        // Build 220 (serious batch 3): the shipped APK is the debug
        // build type (fixed debug signing key, unchanged), but it
        // must not be debuggable - android:debuggable=true let
        // anyone with adb run-as the app and edit its prefs to end
        // a lock. Signing config is untouched, so updates install
        // over the previous build as before.
        debug {
            isDebuggable = false
        }
        release {
            // Build 250: shipped APK is now the release build type, but
            // signed with the SAME fixed key as every debug build before
            // it (debug.keystore / androiddebugkey), so it installs over
            // Build 249 as an update with all settings kept. Minify stays
            // off (separate later step).
            isDebuggable = false
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.work:work-runtime:2.9.0")
    // FileProvider for sharing the focus-card image (build 55).
    implementation("androidx.core:core-ktx:1.13.1")
    // Virtualised vertical page list for the reader's scroll mode (build 140).
    implementation("androidx.recyclerview:recyclerview:1.3.2")
}
