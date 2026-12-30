plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

/*
 * Actual Tides UK for Wear OS watches. Same application id and signing key as the phone
 * app, so Android treats the two as one app (needed if it ever goes on Google Play).
 *
 * The tide model is not copied by hand: the files below are taken from the phone app at
 * build time, together with the model data they read, so the watch always predicts exactly
 * what the phone does.
 */
val phoneSrc = "../app/src/main/java/uk/org/lilliput/pooletides"
val sharedDir = layout.buildDirectory.dir("shared")
val syncShared by tasks.registering(Sync::class) {
    from(phoneSrc) {
        include("TideModel.kt", "Gauges.kt", "Store.kt", "Sources.kt")
        into("java/uk/org/lilliput/pooletides")
    }
    from("../app/src/main/assets") {
        include("gauges.json", "harmonic_args.bin", "poole_astro_10min.bin", "surge_model.json")
        into("assets")
    }
    into(sharedDir)
}

android {
    namespace = "uk.org.lilliput.pooletides.wear"
    compileSdk = 35
    defaultConfig {
        applicationId = "uk.org.lilliput.pooletides"
        minSdk = 30
        targetSdk = 35
        // Watch builds count from 100001 so they never clash with the phone app's numbers.
        versionCode = 100001
        versionName = "0.16.0"
    }
    signingConfigs {
        create("fixed") {
            storeFile = file("../app/poole-tides.jks")
            storePassword = "pooletides"
            keyAlias = "pooletides"
            keyPassword = "pooletides"
        }
    }
    buildTypes {
        debug { signingConfig = signingConfigs.getByName("fixed") }
        release {
            // shrunk: a watch has little storage (about 4 MB instead of 20 MB unshrunk)
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.getByName("fixed")
        }
    }
    sourceSets["main"].java.srcDir(sharedDir.map { it.dir("java") })
    sourceSets["main"].assets.srcDir(sharedDir.map { it.dir("assets") })
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true; buildConfig = true }
    androidResources { noCompress += "bin" }
}

tasks.named("preBuild") { dependsOn(syncShared) }

dependencies {
    val bom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(bom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.wear.compose:compose-material:1.4.0")
    implementation("androidx.wear.compose:compose-foundation:1.4.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("androidx.wear.tiles:tiles:1.4.1")
    implementation("androidx.wear.protolayout:protolayout:1.2.1")
    implementation("androidx.wear.protolayout:protolayout-material:1.2.1")
    implementation("androidx.concurrent:concurrent-futures:1.2.0")
}
