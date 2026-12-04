plugins {
    id("pageboard.compose.library")
    // Screenshot tests of the library and of the editor (recordRoborazziJvm, verifyRoborazziJvm)
    id("pageboard.screenshots")
}

description = "The Pageboard library of documents and folders, with thumbnails and the editor"

kotlin {
    android {
        // Strings and icons are Compose resources (packaged as assets)
        androidResources {
            enable = true
        }
    }

    sourceSets {
        commonMain.dependencies {
            api(project(":pageboard-ui"))
            api(project(":pageboard-store"))
            implementation(libs.androidx.lifecycle.runtimeCompose)
            implementation(libs.compose.runtime)
            implementation(libs.compose.foundation)
            implementation(libs.compose.material3)
            implementation(libs.compose.ui)
            implementation(libs.compose.components.resources)
            api(libs.androidx.lifecycle.viewmodelCompose)
            implementation(libs.navigationevent.compose)
            implementation(libs.kotlinx.coroutines.core)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(compose.materialIconsExtended)
            implementation(libs.kotlinx.coroutines.test)
        }
        androidMain.dependencies {
            implementation(libs.androidx.core.ktx)
        }
        jvmTest.dependencies {
            implementation(compose.desktop.currentOs)
            // The engines of the applications (FileImportTest, the screenshots of the formulas)
            implementation(project(":pageboard-pdf"))
            implementation(project(":pageboard-latex"))
            implementation(libs.compose.uiTest)
            implementation(libs.roborazzi.composeDesktop)
            // The thumbnails of a note of the Room store (ThumbnailBenchmark) and session persistence tests
            implementation(project(":pageboard-store-room"))
            implementation(libs.androidx.room.runtime)
            implementation(libs.androidx.sqlite.bundled)
            implementation(project(":pageboard-store-testing"))
        }
    }
}

compose.resources {
    packageOfResClass = "io.github.valerioisufi.pageboard.explorer.generated.resources"
}
