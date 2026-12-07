// The libraries of Pageboard as another developer uses them: resolved from mavenLocal()
// (./consumer-checks/check.sh publishes them first), with only what each check declares. For a release
// (check.sh --release), the modules it publishes come from the directory they were published to and
// the others from Maven Central, as a user gets them (docs/plans/partial-releases.md).
pluginManagement {
    repositories {
        google()
        // Mirror ahead of mavenCentral to avoid Sonatype 429 rate limits on shared CI runners
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        val release = providers.gradleProperty("pageboard.releaseRepository").orNull
        if (release != null) maven { url = uri(release) } else mavenLocal()
        google()
        // Mirror ahead of mavenCentral to avoid Sonatype 429 rate limits on shared CI runners
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
    }
    versionCatalogs {
        create("libs") {
            from(files("../gradle/libs.versions.toml"))
        }
    }
}

// The JDK of a check (17 for the desktop: the oldest the libraries run on), found or downloaded
plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "pageboard-consumer-checks"

include(":model-jvm")
include(":sync-jvm")
include(":ui-desktop")
include(":library-desktop")
include(":library-ios")
include(":canvas-android")
include(":mix-jvm")
