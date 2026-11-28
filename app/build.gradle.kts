plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.shubh.serverhome"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.shubh.serverhome"
        minSdk = 28
        targetSdk = 33
        versionCode = 2
        versionName = "1.1-beta"
    }

    // Fixed key committed to the repo. Without it every CI run makes a fresh random
    // debug key, and Android refuses to install the new APK over the old one.
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // Signed with the debug key so the release APK is installable for personal use.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        buildConfig = false
    }

    packaging {
        resources.excludes += setOf("META-INF/*.kotlin_module", "DebugProbesKt.bin", "kotlin/**")
    }
}

dependencies {
    // Only dependency: coroutines. UI is plain framework Views (no AppCompat, no Compose).
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
