pluginManagement {
    repositories {
        gradlePluginPortal()
        google()
        mavenCentral()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "Ventoid"
include(":app", ":libusboid-core", ":libusboid-android")

project(":libusboid-core").projectDir = file("vendor/libusboid/libusboid-core")
project(":libusboid-android").projectDir = file("vendor/libusboid/libusboid-android")
