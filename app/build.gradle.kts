plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace  = "io.giktek.smile"
    compileSdk = 37

    defaultConfig {
        applicationId = "io.giktek.smile"
        // 24 (Android 7.0). AndroidX's hard floor is 23; 24 keeps the runtime
        // permission model and ~98% reach while still covering the older budget
        // devices that are the point of this app. Everything above this floor is
        // feature-detected at runtime, never assumed from the SDK level.
        minSdk        = 24
        targetSdk     = 36
        versionCode   = 1
        versionName   = "0.1.0"
        // MediaPipe ships native code for four ABIs; phones in this app's market
        // are ARM. The App Bundle splits these per device anyway.
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }

    // MediaPipe memory-maps its models straight out of the APK, which only works
    // for assets stored uncompressed.
    androidResources { noCompress += listOf("task", "tflite") }

    buildTypes {
        release {
            isMinifyEnabled   = true
            isShrinkResources = true
            // Local testing only: signs release with the debug key so an optimised
            // build can be installed and measured. Debug builds are debuggable, so ART
            // interprets most Compose code - the wheel measured 69 ms per UI frame
            // there, which says nothing about the real app. Replace with a real
            // keystore before distributing.
            signingConfig = signingConfigs.getByName("debug")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    // No `splits { abi }` here: it is mutually exclusive with the App Bundle,
    // which already performs per-ABI delivery itself. v1 also ships zero native
    // libraries (pure Kotlin + GLSL), so there is nothing ABI-specific to split.
    // If native code is added later, restrict ABIs with defaultConfig.ndk.abiFilters
    // rather than reinstating splits.

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures { compose = true }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.lifecycle.runtime)
    implementation(libs.androidx.lifecycle.compose)
    implementation(libs.androidx.activity.compose)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.ui.tooling.prev)
    implementation(libs.compose.material3)
    debugImplementation(libs.compose.ui.tooling)

    implementation(libs.camera.core)
    implementation(libs.camera.camera2)
    implementation(libs.camera.lifecycle)
    implementation(libs.camera.compose)
    implementation(libs.camera.effects)
    implementation(libs.camera.video)

    // On-device hand tracking for live effects. No network, no API key.
    implementation(libs.mediapipe.tasks.vision)
}
