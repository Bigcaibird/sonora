plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.sonora.car"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.sonora.car"
        minSdk = 26
        targetSdk = 29
        versionCode = 10
        versionName = "0.2.8"
        resourceConfigurations += listOf("zh", "en")
    }

    signingConfigs {
        create("release") {
            val ks = rootProject.file("keystore/sonora-release.jks")
            if (ks.exists()) {
                storeFile = ks
                storePassword = "sonora2026"
                keyAlias = "sonora"
                keyPassword = "sonora2026"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            isDebuggable = false
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    packaging {
        resources {
            excludes += setOf(
                "DebugProbesKt.bin",
                "kotlin-tooling-metadata.json",
                "META-INF/*.version",
                "META-INF/proguard/*",
                "META-INF/com.android.tools/**"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }

    kotlinOptions {
        jvmTarget = "1.8"
    }

    buildFeatures {
        viewBinding = true
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("androidx.fragment:fragment-ktx:1.6.2")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.7.0")

    // Standard AndroidX Media3 (ExoPlayer + MediaSessionService)
    implementation("androidx.media3:media3-exoplayer:1.3.1")
    implementation("androidx.media3:media3-session:1.3.1")

    // Networking & Async
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")

    // Lightweight image loading & QR code generation
    implementation("io.coil-kt:coil:2.6.0")
    implementation("com.google.zxing:core:3.5.3")
}
