rootProject.name = "pageboard-kmp"

pluginManagement {
    // Convention plugins of the libraries (pageboard.kmp.library, pageboard.compose.library, pageboard.publish)
    includeBuild("build-logic")
    repositories {
        google {
            mavenContent {
                includeGroupAndSubgroups("androidx")
                includeGroupAndSubgroups("com.android")
                includeGroupAndSubgroups("com.google")
            }
        }
        // Mirror ahead of mavenCentral to avoid Sonatype 429 rate limits on shared CI runners
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        google {
            mavenContent {
                includeGroupAndSubgroups("androidx")
                includeGroupAndSubgroups("com.android")
                includeGroupAndSubgroups("com.google")
            }
        }
        // Mirror ahead of mavenCentral to avoid Sonatype 429 rate limits on shared CI runners
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

// Android-only modules: require the Android SDK (com.android.library / com.android.application).
// If no Android SDK is configured (e.g. on a minimal Linux ARM64 desktop build host), these
// modules are skipped so desktop tasks can be configured and built without an Android SDK.
val hasAndroidSdk: Boolean = run {
    if (providers.gradleProperty("pageboard.android.disabled").orNull == "true") return@run false
    val env = System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT")
    if (env != null && file(env).isDirectory) return@run true
    val localProps = file("local.properties")
    if (localProps.isFile) {
        val props = java.util.Properties().apply {
            localProps.inputStream().use { load(it) }
        }
        val sdkDir = props.getProperty("sdk.dir")
        if (sdkDir != null && file(sdkDir).isDirectory) return@run true
    }
    false
}

fun includeLibrary(name: String) {
    include(":$name")
    project(":$name").projectDir = file("libraries/$name")
}

if (hasAndroidSdk) {
    includeLibrary("pageboard-native-ink")
    includeLibrary("pageboard-native-tex")
    includeLibrary("pageboard-native-pdfium")
    includeLibrary("pageboard-native-audio")
    includeLibrary("pageboard-native-iroh")
}
includeLibrary("pageboard-bom")
includeLibrary("pageboard-platform")
includeLibrary("pageboard-model")
includeLibrary("pageboard-html")
includeLibrary("pageboard-ink")
includeLibrary("pageboard-canvas")
includeLibrary("pageboard-store")
includeLibrary("pageboard-store-room")
includeLibrary("pageboard-store-testing")
includeLibrary("pageboard-latex")
includeLibrary("pageboard-pdf")
includeLibrary("pageboard-ui")
includeLibrary("pageboard-explorer")
includeLibrary("pageboard-ml")
includeLibrary("pageboard-handwriting")
includeLibrary("pageboard-handwriting-mlkit")
includeLibrary("pageboard-handwriting-pencilkit")
includeLibrary("pageboard-handwriting-windows")
includeLibrary("pageboard-handwriting-ui")
includeLibrary("pageboard-ml-litert")
includeLibrary("pageboard-search")
includeLibrary("pageboard-search-ui")
includeLibrary("pageboard-agent")
includeLibrary("pageboard-agent-ui")
includeLibrary("pageboard-lecture")
includeLibrary("pageboard-lecture-ui")
includeLibrary("pageboard-sync-protocol")
includeLibrary("pageboard-sync")
includeLibrary("pageboard-sync-lan")
includeLibrary("pageboard-sync-iroh")
includeLibrary("pageboard-sync-ui")
includeLibrary("pageboard-export")
includeLibrary("pageboard-export-ui")

// Sample application: how to build an application with the Pageboard modules
include(":sample-shared")
include(":sample-desktop")
project(":sample-shared").projectDir = file("apps/sample/shared")
project(":sample-desktop").projectDir = file("apps/sample/desktopApp")
if (hasAndroidSdk) {
    include(":sample-android")
    project(":sample-android").projectDir = file("apps/sample/androidApp")
}

// PencilNotes: the note-taking application built on Pageboard
include(":pencilnotes-shared")
include(":pencilnotes-desktop")
project(":pencilnotes-shared").projectDir = file("apps/pencilnotes/shared")
project(":pencilnotes-desktop").projectDir = file("apps/pencilnotes/desktopApp")
if (hasAndroidSdk) {
    include(":pencilnotes-android")
    project(":pencilnotes-android").projectDir = file("apps/pencilnotes/androidApp")
}
