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
    }
}
rootProject.name = "DineX"
// DINEX_CLOUD_ONLY=1 (or the older TELLEX_CLOUD_ONLY=1) builds just the server (Docker / CI without the Android SDK).
if (System.getenv("DINEX_CLOUD_ONLY") != "1" && System.getenv("TELLEX_CLOUD_ONLY") != "1") include(":app")
include(":cloud")
