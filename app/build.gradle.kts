plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "app.tsukihime.remaster.allages"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.tsukihime.remaster.allages"
        minSdk = 26
        targetSdk = 35
        versionCode = 195
        versionName = "1.9.5"
    }

    signingConfigs {
        create("release") {
            val keystoreFile = file("release-signing.jks")
            if (keystoreFile.exists()) {
                storeFile = keystoreFile
                storePassword = System.getenv("KEYSTORE_PASSWORD") ?: "tsukihime_allages_2026"
                keyAlias = System.getenv("KEY_ALIAS") ?: "tsukihime"
                keyPassword = System.getenv("KEY_PASSWORD") ?: "tsukihime_allages_2026"
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            val keystoreFile = file("release-signing.jks")
            signingConfig = if (keystoreFile.exists()) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            isMinifyEnabled = false
        }
    }

    androidResources {
        // Keep compressed audio/image/wasm files uncompressed inside the APK so AssetManager
        // can memory-map them directly (zero-copy) and support HTTP 206 Range seeking.
        noCompress += listOf(
            "opus", "ogg", "mp3", "m4a", "wav", "flac",
            "webp", "png", "jpg", "jpeg", "gif", "avif",
            "wasm", "bin", "mp4", "webm"
        )
        // Override default aapt2 ignoreAssetsPattern (which drops <dir>_* folders starting with underscore!)
        ignoreAssetsPattern = "!.svn:!.git:!.ds_store:!*.scc:!CVS:!thumbs.db:!picasa.ini:!*~"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.webkit:webkit:1.12.1")
}
