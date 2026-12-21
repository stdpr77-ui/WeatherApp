plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "ru.efimov.weather"
    compileSdk = 35

    defaultConfig {
        applicationId = "ru.efimov.weather"
        minSdk = 26
        targetSdk = 35
        versionCode = 23
        versionName = "0.23.0"
    }

    signingConfigs {
        create("stableDebug") {
            val keystorePath = System.getenv("WEATHERAPP_DEBUG_KEYSTORE")
                ?: error("Original WeatherApp signing key was not selected by CI")
            storeFile = file(keystorePath)
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        getByName("debug") {
            signingConfig = signingConfigs.getByName("stableDebug")
        }
    }

    buildFeatures {
        compose = true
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
    implementation(platform("androidx.compose:compose-bom:2024.09.00"))
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    // Bundled Chromium Cronet: independent Chromium/BoringSSL network stack.
    implementation("org.chromium.net:cronet-bundled:500.1.0")
    // Temporary independent TLS 1.2 diagnostic client; Cronet remains the production stack.
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    debugImplementation("androidx.compose.ui:ui-tooling")
}
