pluginManagement {
    includeBuild("native-load-gradle-plugin")
    repositories {
        // Resolve published artifacts from their canonical repositories first.
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
includeBuild("parser")
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        maven("https://jitpack.io")
    }
}
rootProject.name = "M3U"
include(
    ":app:smartphone",
    ":app:tv"
)
include(":core", ":core:foundation")
include(
    ":extension:api",
    ":extension:runtime",
    ":extension:transport-android",
    ":extension:sdk-android",
)
include(":data")
include(
    ":business:foryou",
    ":business:favorite",
    ":business:setting",
    ":business:playlist",
    ":business:playlist-configuration",
    ":business:channel",
)
include(
    ":baselineprofile:smartphone",
    ":baselineprofile:tv"
)
include(":i18n")
include(":testing:device-benchmark")
include(":testing:mock-server")
include(":testing:extension-reference")
include(":samples:hello-extension")
include(
    ":lint:annotation",
    ":lint:processor"
)
