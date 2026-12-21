plugins {
    id("com.android.application")
}

// Local builds remain usable before Firebase project configuration is supplied.
if (file("google-services.json").exists()) {
    apply(plugin = "com.google.gms.google-services")
}

val debugApiBaseUrl = providers.gradleProperty("chatappDebugApiBaseUrl")
    .orElse("http://10.0.2.2:8080/")
    .get()

android {
    namespace = "com.chatapp.android"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.chatapp.android"
        minSdk = 31
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0-local"
        testInstrumentationRunner = if (providers.gradleProperty("chatappDemoSeedInstrumentation").orNull == "true") {
            "com.chatapp.android.test.DemoSeedInstrumentation"
        } else {
            "com.chatapp.android.test.GlobalSearchRegressionInstrumentation"
        }
    }

    buildTypes {
        debug {
            buildConfigField("String", "API_BASE_URL", "\"$debugApiBaseUrl\"")
            buildConfigField("boolean", "ALLOW_CLEARTEXT_LOCAL_API", "true")
        }
        release {
            buildConfigField("String", "API_BASE_URL", "\"https://replace-before-release.invalid/\"")
            buildConfigField("boolean", "ALLOW_CLEARTEXT_LOCAL_API", "false")
            isMinifyEnabled = false
        }
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    val roomVersion = "2.8.5"

    // WebSocket is used only for lightweight event IDs; ciphertext is fetched through the authenticated API.
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("io.github.webrtc-sdk:android:150.7871.10")
    implementation("com.google.zxing:core:3.5.4")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation("androidx.core:core:1.13.0")
    implementation(platform("com.google.firebase:firebase-bom:34.19.0"))
    implementation("com.google.firebase:firebase-messaging")
    implementation("androidx.work:work-runtime:2.11.0")

    // Room 2.x keeps Java annotationProcessor support for this Java-only Android module.
    implementation("androidx.room:room-runtime:$roomVersion")
    annotationProcessor("androidx.room:room-compiler:$roomVersion")
    implementation("androidx.lifecycle:lifecycle-livedata:2.11.0")
}
