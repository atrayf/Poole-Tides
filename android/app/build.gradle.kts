plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "uk.org.lilliput.pooletides"
    compileSdk = 35
    defaultConfig {
        applicationId = "uk.org.lilliput.pooletides"
        minSdk = 26
        targetSdk = 35
        // Phone builds jumped from 49 to 200050 (v0.16.1) so they always install over the watch
        // build (100001 and up) if that lands on a phone by mistake, and a watch APK can never
        // replace the phone app (Android refuses a lower version). Keep phone codes above 200000.
        versionCode = 200051
        versionName = "0.16.2"
    }
    // One fixed key for every build (cloud or PC, debug or release), so a new APK always
    // installs over the old one. The key is in the repo on purpose: this app is side-loaded,
    // not on the Play Store. Use a private key if it is ever published there.
    signingConfigs {
        create("fixed") {
            storeFile = file("poole-tides.jks")
            storePassword = "pooletides"
            keyAlias = "pooletides"
            keyPassword = "pooletides"
        }
    }
    buildTypes {
        debug { signingConfig = signingConfigs.getByName("fixed") }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("fixed")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true; buildConfig = true }
    androidResources { noCompress += "bin" }
}

dependencies {
    val bom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(bom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
