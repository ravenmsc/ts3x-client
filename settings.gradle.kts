pluginManagement {
    repositories {
        google()
        // A CI-only mirror reduces direct requests to Maven Central from hosted runners.
        if (System.getenv("TS3X_CI_MAVEN_MIRROR") == "true") {
            maven("https://maven-central.storage-download.googleapis.com/maven2/") {
                name = "GoogleMavenCentralMirror"
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        if (System.getenv("TS3X_CI_MAVEN_MIRROR") == "true") {
            maven("https://maven-central.storage-download.googleapis.com/maven2/") {
                name = "GoogleMavenCentralMirror"
            }
        }
        mavenCentral()
        maven("https://jitpack.io")
    }
}
rootProject.name = "TS3XClient"
include(":app")
include(":protocol")
include(":ts3j")
