plugins {
    // this is necessary to avoid the plugins to be loaded multiple times
    // in each subproject's classloader
    alias(libs.plugins.androidApplication) apply false
    alias(libs.plugins.androidLibrary) apply false
    alias(libs.plugins.androidMultiplatformLibrary) apply false
    alias(libs.plugins.composeMultiplatform) apply false
    alias(libs.plugins.composeCompiler) apply false
    alias(libs.plugins.kotlinJvm) apply false
    alias(libs.plugins.kotlinMultiplatform) apply false
    alias(libs.plugins.androidxRoom) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.roborazzi) apply false
    alias(libs.plugins.kotlinSerialization) apply false
    alias(libs.plugins.mavenPublish) apply false
    // The documentation of the libraries: each one, and all of them together (dokkaGenerate)
    alias(libs.plugins.dokka)
    // Native download and build tasks on the root without loading convention (docs/plans/ci-pr-wait.md)
    id("pageboard.native.tools")
    // Releases of the modules that changed (docs/plans/partial-releases.md): releasePlan, checkRelease,
    // publishRelease, without loading convention plugins in the root script
    id("pageboard.release")
}

// The documentation of every library together: ./gradlew :dokkaGenerate (build/dokka/html)
dependencies {
    for (library in subprojects.filter { it.name.startsWith("pageboard-") && !it.name.startsWith("pageboard-native-") && it.name != "pageboard-bom" }) {
        dokka(project(library.path))
    }
}

dokka {
    moduleName.set("Pageboard")
}

// The version of PencilNotes is gradle.properties' on every platform: Android and the desktop read
// it, the Xcode project of iOS repeats it (pencilnotes-release.yml runs this check)
tasks.register("checkPencilNotesVersion") {
    group = "verification"
    description = "Checks that the iOS application has the version of PencilNotes of gradle.properties"
    val version = providers.gradleProperty("PENCILNOTES_VERSION")
    val code = providers.gradleProperty("PENCILNOTES_VERSION_CODE")
    val xcconfig = providers.fileContents(layout.projectDirectory.file("apps/pencilnotes/iosApp/Configuration/Config.xcconfig")).asText
    doLast {
        fun setting(name: String) = xcconfig.get().lines().firstOrNull { it.startsWith("$name=") }?.substringAfter('=')?.trim()
        check(setting("MARKETING_VERSION") == version.get()) { "MARKETING_VERSION of Config.xcconfig is not PENCILNOTES_VERSION=${version.get()}" }
        check(setting("CURRENT_PROJECT_VERSION") == code.get()) { "CURRENT_PROJECT_VERSION of Config.xcconfig is not PENCILNOTES_VERSION_CODE=${code.get()}" }
    }
}
