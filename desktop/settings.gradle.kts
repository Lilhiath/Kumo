pluginManagement {
    repositories {
        mavenCentral()
        gradlePluginPortal()
        google()
    }
}
dependencyResolutionManagement {
    repositories {
        mavenCentral()
        google()
    }
}

// Standalone build: NOT part of the Android project (its settings.gradle.kts doesn't include it).
rootProject.name = "kumo-desktop"
