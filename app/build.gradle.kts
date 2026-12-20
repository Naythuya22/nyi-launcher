import java.io.File

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Release signing is optional for the very first build.
// CI sets these environment variables from GitHub secrets when they exist.
// Without them we deliberately fall back to the debug key so the first APK
// is still installable; README explains the one-time uninstall this can cause
// later when switching to a real release key.
val keystorePath = System.getenv("KEYSTORE_FILE")?.takeIf { it.isNotBlank() }
val hasReleaseKey = keystorePath != null && File(keystorePath).exists()

android {
    namespace = "com.kohtet.nyi"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.kohtet.nyi"
        minSdk = 26
        targetSdk = 35
        versionCode = 15
        versionName = "0.10.0"
    }

    signingConfigs {
        if (hasReleaseKey) {
            create("release") {
                storeFile = File(keystorePath!!)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            // Tiny launcher: minification buys almost nothing and adds a
            // class of release-only surprises. Keep it off for v0.1.
            isMinifyEnabled = false
            signingConfig = if (hasReleaseKey) {
                println("Signing release APK with the release keystore from CI secrets.")
                signingConfigs.getByName("release")
            } else {
                println("WARNING: no release keystore secrets found; signing release APK with the DEBUG key.")
                signingConfigs.getByName("debug")
            }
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
    // ComponentActivity gives us the modern Activity Result APIs
    // (file chooser + runtime permissions) without AppCompat's weight.
    implementation("androidx.activity:activity-ktx:1.9.3")
    // ContextCompat (permission checks) + window-inset handling for
    // targetSdk 35 edge-to-edge.
    implementation("androidx.core:core-ktx:1.15.0")
    // v0.10.0 watchdog periodic check.
    implementation("androidx.work:work-runtime-ktx:2.10.0")

    testImplementation("junit:junit:4.13.2")
}
