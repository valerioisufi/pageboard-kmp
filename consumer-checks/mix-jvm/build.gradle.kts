// Every library of Pageboard of the desktop together, at the versions of the BOM: each class, method and
// field of Pageboard that one uses is in the one that has it, whichever releases they come from
// (docs/plans/partial-releases.md)
plugins {
    alias(libs.plugins.kotlinJvm)
    application
}

kotlin {
    jvmToolchain(21)
}

/** The version of Pageboard checked (see the root build). */
val pageboardVersion: String = rootProject.extra["pageboardVersion"] as String

/** Every library, but the ones of Android alone. */
val libraries: List<String> = providers.fileContents(rootProject.layout.projectDirectory.file("../gradle/module-versions.properties")).asText.get()
    .lines().filter { it.startsWith("pageboard-") }.map { it.substringBefore('=') }
    .filter { !it.startsWith("pageboard-native-") && it != "pageboard-handwriting-mlkit" }

dependencies {
    runtimeOnly(platform("io.github.valerioisufi:pageboard-bom:$pageboardVersion"))
    for (library in libraries) runtimeOnly("io.github.valerioisufi:$library")
    implementation("org.ow2.asm:asm:9.8")
}

application {
    mainClass = "CheckMixKt"
}

tasks.named<JavaExec>("run") {
    args(libraries.size)
}

tasks.named("check") {
    dependsOn(tasks.named("run"))
}
