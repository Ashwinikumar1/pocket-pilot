plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.mobilecontrol.agent"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.mobilecontrol.agent"
        minSdk = 26          // Android 8.0
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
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

// Dependencies: only OkHttp, for the outbound WebSocket to Cloud Run (Android has no
// platform WebSocket client; OkHttp is the de-facto standard and handles TLS correctly).
// The local dev MCP server, JSON (org.json) and audio still use platform APIs only.
dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
