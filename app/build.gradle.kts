plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.google.devtools.ksp")
}

android {
    namespace = "com.zenoplayer.app"
    // compileSdk 36 is required by libVLC 3.7.8 (its AAR declares
    // minCompileSdk 36).
    compileSdk = 36

    defaultConfig {
        applicationId = "com.zenoplayer.app"
        // v1.0.2 (G5): minSdk 23 (spec), targetSdk 36. Lowering minSdk
        // to 23 requires guarding API 26+ calls (AudioFocusRequest,
        // PictureInPictureParams, NotificationChannel,
        // startForegroundService) — guarded in PlayerController,
        // PlayerActivity, PlaybackService, SelfTest.
        minSdk = 23
        targetSdk = 36
        versionCode = 3
        versionName = "1.0.2"
        // Restrict packaged native libraries to the two ARM ABIs.
        // This is what actually limits the UNIVERSAL apk: the splits
        // include() list below only limits the per-ABI split APKs.
        ndk {
            abiFilters += listOf("armeabi-v7a", "arm64-v8a")
        }
    }

    buildToolsVersion = "36.0.0"

    // Universal APK: ONE file with both ARM ABIs (arm64-v8a + armeabi-v7a)
    // so the same APK installs on 64-bit and 32-bit phones, tablets and
    // TV boxes. Per-ABI splits are still produced, but only the universal
    // APK is published on the release.
    splits {
        abi {
            isEnable = true
            reset()
            include("armeabi-v7a", "arm64-v8a")
            isUniversalApk = true
        }
    }

    signingConfigs {
        create("release") {
            // Release keystore is decoded from the RELEASE_KEYSTORE_BASE64
            // GitHub secret at build time; never committed to the repo.
            // Same permanent key as v1.0.0/v1.0.1 — NEVER generate a new one.
            val keystorePath = System.getenv("RELEASE_KEYSTORE_PATH")
            if (!keystorePath.isNullOrBlank()) {
                storeFile = file(keystorePath)
                storeType = "PKCS12"
                storePassword = System.getenv("RELEASE_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("RELEASE_KEY_ALIAS")
                keyPassword = System.getenv("RELEASE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (!System.getenv("RELEASE_KEYSTORE_PATH").isNullOrBlank()) {
                signingConfig = signingConfigs.getByName("release")
            }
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
        viewBinding = true
        buildConfig = true
    }
}

dependencies {
    // v1.0.2 dependency table (verified 2026-11-30, all latest STABLE —
    // no alpha/beta/RC). core-ktx stays 1.18.0: 1.19.x needs
    // minCompileSdk 37 and there is no SDK 37 platform.
    implementation("androidx.core:core-ktx:1.18.0")
    implementation("androidx.appcompat:appcompat:1.8.0")
    implementation("com.google.android.material:material:1.14.0")
    implementation("androidx.constraintlayout:constraintlayout:2.2.2")
    implementation("androidx.recyclerview:recyclerview:1.4.0")
    implementation("androidx.activity:activity-ktx:1.13.0")
    implementation("androidx.fragment:fragment-ktx:1.9.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.11.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.11.1")
    implementation("androidx.lifecycle:lifecycle-livedata-ktx:2.11.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("com.google.guava:guava:33.8.0-android")

    // Media compat — NotificationCompat.MediaStyle for the playback
    // notification (framework MediaSession token).
    implementation("androidx.media:media:1.8.0")

    // Media3 — primary engine (ExoPlayer) + media session (background
    // playback + notification) + UI surface. v1.0.2 adds
    // media3-exoplayer-dash (G4 — DASH was entirely absent).
    implementation("androidx.media3:media3-exoplayer:1.11.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.11.1")
    implementation("androidx.media3:media3-exoplayer-dash:1.11.1")
    implementation("androidx.media3:media3-database:1.11.1")
    implementation("androidx.media3:media3-session:1.11.1")
    implementation("androidx.media3:media3-common:1.11.1")
    implementation("androidx.media3:media3-ui:1.11.1")
    implementation("androidx.media3:media3-datasource:1.11.1")
    implementation("androidx.media3:media3-extractor:1.11.1")

    // libVLC — secondary engine: sole fallback for rare formats, corrupt
    // files, RTSP/MMS, ISO/DVD. ExoPlayer stays the default engine.
    implementation("org.videolan.android:libvlc-all:3.7.8")

    // Room — the single local database: resume positions, favorites,
    // watch history, ratings, playlists, sources, EPG cache.
    implementation("androidx.room:room-runtime:2.8.5")
    implementation("androidx.room:room-ktx:2.8.5")
    ksp("androidx.room:room-compiler:2.8.5")

    // OkHttp — M3U/EPG/subtitle downloads, in-app updater, error reports.
    implementation("com.squareup.okhttp3:okhttp:5.5.1")

    // DNS-over-HTTPS (plan 12-ج): the selected DNS provider.
    implementation("com.squareup.okhttp3:okhttp-dnsoverhttps:5.5.1")

    // Media3 OkHttp data source (plan 12-ج + 12-ب): ExoPlayer's HTTP
    // through OkHttp, so it uses the selected DNS + the VLC User-Agent.
    implementation("androidx.media3:media3-datasource-okhttp:1.11.1")

    // Chromecast — Cast SDK (sender): cast video to TV, phone stays remote.
    implementation("com.google.android.gms:play-services-cast-framework:23.0.0")

    // SMB — LAN browsing (jcifs-ng): NAS / Windows shares / FTP roots.
    implementation("eu.agno3.jcifs:jcifs-ng:2.1.10")
}
