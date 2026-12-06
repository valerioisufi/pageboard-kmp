plugins {
    id("pageboard.kmp.library")
}

description = "Local network peer discovery for Pageboard synchronization (mDNS / DNS-SD)"

kotlin {
    sourceSets {
        commonMain.dependencies {
            api(project(":pageboard-sync"))
            implementation(libs.kotlinx.coroutines.core)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutines.test)
        }
        jvmMain.dependencies {
            implementation(libs.jmdns)
        }
    }
}

// The sync of Pageboard is experimental for its users; the modules of the repository use it freely
kotlin {
    sourceSets.all {
        languageSettings.optIn("io.github.valerioisufi.pageboard.sync.protocol.ExperimentalSyncApi")
    }
}
