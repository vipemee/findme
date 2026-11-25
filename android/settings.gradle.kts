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
        // MapLibre est sur mavenCentral ; UnifiedPush (android-connector) via JitPack si besoin.
        maven("https://jitpack.io")
    }
}
rootProject.name = "FindMe"
include(":app")
