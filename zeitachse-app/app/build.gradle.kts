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
        versionCode = 14
        versionName = "1.13"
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
    // Nur Play Services für Geofences. Bewusst kein AppCompat/AndroidX-Core/
    // Security-Crypto: Plattform-APIs reichen und der manuelle Build kann
    // keine falschen KMP-Artefakte (leere collection/annotation-JARs) ziehen,
    // die in 1.1 zum Start-Absturz (NoClassDefFoundError) führten.
    implementation("com.google.android.gms:play-services-location:21.3.0")
}
