plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "de.cramer.zeitachse"
    compileSdk = 35

    defaultConfig {
        applicationId = "de.cramer.zeitachse"
        minSdk = 26
        targetSdk = 35
        versionCode = 2
        versionName = "1.1"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    // EncryptedSharedPreferences (Refresh-Token, durch Android Keystore geschützt)
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    // Geofencing (ENTER / EXIT / DWELL)
    implementation("com.google.android.gms:play-services-location:21.3.0")
}
