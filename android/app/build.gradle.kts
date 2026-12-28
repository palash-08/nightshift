plugins {
    id("com.android.application") version "8.7.3"
    id("org.jetbrains.kotlin.android") version "2.0.21"
    id("org.jetbrains.kotlin.plugin.compose") version "2.0.21"
}

android {
    namespace = "pro.palash.nightshift"
    compileSdk = 35
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    defaultConfig {
        applicationId = "pro.palash.nightshift"
        minSdk = 26
        targetSdk = 35
        versionCode = 3
        versionName = "1.0.1"
    }
    // An unconfigured release stays unsigned. Never substitute the debug key.
    val keyStorePath = System.getenv("NIGHTSHIFT_KEYSTORE_PATH") ?: System.getenv("NIGHTSHIFT_KEYSTORE")
    val storeSecret = System.getenv("NIGHTSHIFT_KEYSTORE_PASSWORD")
    val alias = System.getenv("NIGHTSHIFT_KEYSTORE_ALIAS")
    val keySecret = System.getenv("NIGHTSHIFT_KEYSTORE_KEY_PASSWORD") ?: storeSecret
    val releaseKey = if (listOf(keyStorePath, storeSecret, alias, keySecret).all { !it.isNullOrBlank() }) {
        signingConfigs.create("release") {
            storeFile = rootProject.file(requireNotNull(keyStorePath))
            storePassword = storeSecret
            keyAlias = alias
            keyPassword = keySecret
        }
    } else null
    buildTypes {
        release {
            signingConfig = releaseKey
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    buildFeatures { compose = true; buildConfig = true }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.10.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
