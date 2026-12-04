plugins {
    id("pageboard.kmp.library")
}

description = "LiteRT-LM as the runtime of the local models of Pageboard (Gemma 4, EmbeddingGemma 2)"

kotlin {
    // The C API of LiteRT-LM is opened at run time (LiteRtEngine.ios.kt), never linked: the iOS tests
    // find the framework of build/litertlm/CLiteRTLM.xcframework by their rpath
    listOf(iosArm64() to "ios-arm64", iosSimulatorArm64() to "ios-arm64-simulator").forEach { (target, slice) ->
        target.binaries.getTest("DEBUG").linkerOpts(
            "-rpath", rootProject.layout.buildDirectory.dir("litertlm/CLiteRTLM.xcframework/$slice").get().asFile.absolutePath
        )
    }

    sourceSets {
        iosTest.dependencies {
            implementation(libs.kotlinx.coroutines.test)
        }
        commonMain.dependencies {
            api(project(":pageboard-ml"))
            implementation(libs.kotlinx.coroutines.core)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
        }
        androidMain.dependencies {
            implementation(libs.litertlm.android)
        }
        iosMain.dependencies {
            // The messages of the C API are JSON (the framework is opened at run time, see LiteRtEngine.ios.kt)
            implementation(libs.kotlinx.serialization.json)
        }
        jvmMain.dependencies {
            // Its JNI libraries for every desktop platform it is built for, inside its jar
            implementation(libs.litertlm.jvm)
        }
        jvmTest.dependencies {
            implementation(libs.kotlinx.coroutines.test)
            // The bench checks the answers in the JSON of their schema
            implementation(libs.kotlinx.serialization.json)
        }
    }
}

// The bench of the local models, never part of jvmTest: with the models of <scratch dir>/models
// (downloaded first when -Ppageboard.bench.download lists their ids), it writes <scratch dir>/bench.md:
//   ./gradlew :pageboard-ml-litert:jvmTest --tests '*LiteRtBench*' -Ppageboard.bench=<scratch dir>
val benchDirectory = providers.gradleProperty("pageboard.bench")
val benchDownloads = providers.gradleProperty("pageboard.bench.download")
tasks.named<Test>("jvmTest") {
    if (benchDirectory.isPresent) {
        systemProperty("pageboard.bench", benchDirectory.get())
        systemProperty("pageboard.bench.download", benchDownloads.getOrElse(""))
        systemProperty("pageboard.bench.models", providers.gradleProperty("pageboard.bench.models").getOrElse(""))
        outputs.upToDateWhen { false }
        testLogging.showStandardStreams = true
    }
}

// The iOS tests open the framework of the release
tasks.matching { it.name == "linkDebugTestIosSimulatorArm64" || it.name == "linkDebugTestIosArm64" }.configureEach {
    dependsOn(":prepareLiteRtLmXcframework")
}

// The bench on the iOS simulator (EmbeddingGemma 2 of <bench>/models), never part of the tests:
//   ./gradlew :pageboard-ml-litert:iosSimulatorArm64Test -Ppageboard.bench=<scratch dir>
tasks.withType<org.jetbrains.kotlin.gradle.targets.native.tasks.KotlinNativeSimulatorTest>().configureEach {
    if (benchDirectory.isPresent) {
        environment("PAGEBOARD_BENCH", benchDirectory.get())
        // simctl gives the process the variables with this prefix
        environment("SIMCTL_CHILD_PAGEBOARD_BENCH", benchDirectory.get())
        outputs.upToDateWhen { false }
    }
}
