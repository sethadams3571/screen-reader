pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        // The OCR library (Tesseract4Android) is published on JitPack.
        maven("https://jitpack.io") {
            content {
                includeGroup("cz.adaptech.tesseract4android")
                includeGroup("com.github.adaptech-cz")
            }
        }
    }
}
rootProject.name = "screen-reader"
include(":app")
