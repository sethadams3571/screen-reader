plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.seth.screenreader"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.aren_screen_reader.pilot"
        minSdk = 26
        targetSdk = 34
        // The release workflow passes -PversionCode=<run number>, so every upload to Google Play is higher.
        versionCode = (project.findProperty("versionCode") as String?)?.toInt() ?: 1
        versionName = "0.4"
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    // Fixed debug key so every build can be installed over the previous one.
    signingConfigs {
        // Upload key for Google Play. Values come from GitHub secrets, never from the repo.
        create("release") {
            val path = System.getenv("KEYSTORE_PATH")
            if (path != null) {
                storeFile = file(path)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEYSTORE_PASSWORD")
            }
        }
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        getByName("debug") {
            signingConfig = signingConfigs.getByName("debug")
        }
        getByName("release") {
            // Signed only when the release workflow provides the upload key.
            if (System.getenv("KEYSTORE_PATH") != null) {
                signingConfig = signingConfigs.getByName("release")
            }
            isMinifyEnabled = false
        }
    }

    lint {
        checkReleaseBuilds = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

// The build workflow passes the newest published OCR library version with -PtessVersion.
val tessVersion = (project.findProperty("tessVersion") as String?) ?: "4.7.0"

dependencies {
    // Speech library, downloaded by the build workflow into app/libs.
    implementation(files("libs/sherpa-onnx.aar"))
    // Unpacks the voice downloads (tar.bz2).
    implementation("org.apache.commons:commons-compress:1.26.2")
    // Reads text from screenshots (OCR) for images and scanned pages.
    implementation("cz.adaptech.tesseract4android:tesseract4android:$tessVersion")
    // Offline Arabic <-> English translation.
    implementation("com.google.mlkit:translate:17.0.3")
}
