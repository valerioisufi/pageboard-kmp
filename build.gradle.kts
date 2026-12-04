import java.io.StringReader
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.Properties
import javax.inject.Inject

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
    // The classes of the native tasks of this script, and only those (docs/plans/ci-pr-wait.md)
    id("pageboard.native.tools") apply false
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
    val xcconfig = providers.fileContents(layout.projectDirectory.file("pencilnotes/iosApp/Configuration/Config.xcconfig")).asText
    doLast {
        fun setting(name: String) = xcconfig.get().lines().firstOrNull { it.startsWith("$name=") }?.substringAfter('=')?.trim()
        check(setting("MARKETING_VERSION") == version.get()) { "MARKETING_VERSION of Config.xcconfig is not PENCILNOTES_VERSION=${version.get()}" }
        check(setting("CURRENT_PROJECT_VERSION") == code.get()) { "CURRENT_PROJECT_VERSION of Config.xcconfig is not PENCILNOTES_VERSION_CODE=${code.get()}" }
    }
}
// =====================================================================================
// iOS native engines (Google Ink, MicroTeX, PDFium bridge), linked statically through cinterop.
// Each task builds native/build/ios/<sdk>/lib/libpageboard_{ink,tex,pdf}.a
// =====================================================================================
val nativeSourcesDir = layout.projectDirectory.dir("native")
mapOf("iphoneos" to "ios-device-arm64", "iphonesimulator" to "ios-simulator-arm64").forEach { (sdk, pdfiumPackage) ->
    tasks.register<Exec>("buildIosNativeLibs-$sdk") {
        group = "native"
        description = "Builds the Google Ink, MicroTeX, PDFium bridge and audio codecs static libraries for the $sdk SDK"
        onlyIf { System.getProperty("os.name").lowercase().contains("mac") }
        dependsOn(":extractPdfium-$pdfiumPackage", ":extractOpusSource", ":extractAacSource")
        inputs.property("pdfium", "$pdfiumVersion/$pdfiumPackage")
        inputs.property("opusVersion", opusVersion)
        inputs.property("aacVersion", aacVersion)
        inputs.property("appleToolchain", appleToolchainVersion())
        outputs.cacheIf { true }
        environment("PAGEBOARD_PDFIUM_DIR", layout.buildDirectory.dir("pdfium/$pdfiumPackage").get().asFile.absolutePath)
        environment("PAGEBOARD_OPUS_DIR", opusSourceDir.get().asFile.absolutePath)
        environment("PAGEBOARD_AAC_DIR", aacSourceDir.get().asFile.absolutePath)
        inputs.files(
            fileTree(nativeSourcesDir) {
                include("CMakeLists.txt", "bridges/**", "tex/src/**", "tex/port/**", "ink/ink/**", "external/**", "scripts/build_ios.sh")
                exclude("build/**")
            }
        ).withPropertyName("nativeSources").withPathSensitivity(PathSensitivity.RELATIVE)
        outputs.dir(nativeSourcesDir.dir("build/ios/$sdk/lib")).withPropertyName("libraries")
        workingDir(nativeSourcesDir)
        commandLine("bash", "scripts/build_ios.sh", sdk)
    }
}

// =====================================================================================
// PDFium: prebuilt packages of bblanchon/pdfium-binaries, downloaded on demand, verified
// against the SHA-256 checksums of native/pdfium/pdfium.properties and extracted into
// build/pdfium/<package>/ (lib/, include/, licenses/). No PDFium binary is versioned.
//   preparePdfiumDesktop       host package (-Ppageboard.pdfium.desktop=all: every desktop package)
//   preparePdfiumJvmResources  libpdfium + licenses as jvmMain resources of :pageboard-pdf
//   preparePdfiumAndroid       armeabi-v7a, arm64-v8a, x86_64 packages
//   assemblePdfiumXcframework  build/pdfium/PDFium.xcframework (device + simulator, macOS only)
// =====================================================================================

/**
 * Downloads [url] into [destination], failing unless its SHA-256 digest is [sha256]. A file already
 * there with that digest is kept, as when the CI restores it. An error of the network is tried
 * again for a few minutes; a wrong digest is not.
 */
@CacheableTask
abstract class DownloadVerifiedFile : DefaultTask() {
    @get:Input
    abstract val url: Property<String>

    @get:Input
    abstract val sha256: Property<String>

    @get:OutputFile
    abstract val destination: RegularFileProperty

    @TaskAction
    fun download() {
        val target = destination.get().asFile
        val partial = File(target.parentFile, "${target.name}.part")
        target.parentFile.mkdirs()
        if (target.isFile) {
            val present = MessageDigest.getInstance("SHA-256").digest(target.readBytes())
            if (present.joinToString("") { "%02x".format(it) }.equals(sha256.get(), ignoreCase = true)) return
        }

        var attempt = 1
        var digest = MessageDigest.getInstance("SHA-256")
        while (true) {
            try {
                digest = MessageDigest.getInstance("SHA-256")
                DigestInputStream(URI(url.get()).toURL().openStream(), digest).use { input ->
                    partial.outputStream().use { input.copyTo(it) }
                }
                break
            } catch (e: java.io.IOException) {
                if (attempt == 6) throw e
                logger.warn("Download of ${url.get()} failed (attempt $attempt of 6): $e")
                Thread.sleep(5_000L shl (attempt - 1))
                attempt++
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        if (!actual.equals(sha256.get(), ignoreCase = true)) {
            partial.delete()
            throw GradleException("Checksum mismatch for ${url.get()}: expected ${sha256.get()}, got $actual")
        }
        Files.move(partial.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }
}

/**
 * Extracts a pdfium-binaries archive. The macOS dylibs carry a relative install name
 * (./libpdfium.dylib): it is rewritten to @rpath/libpdfium.dylib so that the JNI bridge finds
 * the library next to itself.
 */
@CacheableTask
abstract class ExtractPdfium @Inject constructor(
    private val archives: ArchiveOperations,
    private val fileSystem: FileSystemOperations,
    private val execOperations: ExecOperations
) : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val archive: RegularFileProperty

    @get:Input
    abstract val fixMacInstallName: Property<Boolean>

    @get:OutputDirectory
    abstract val destination: DirectoryProperty

    @TaskAction
    fun extract() {
        fileSystem.sync {
            from(archives.tarTree(archives.gzip(archive.get().asFile)))
            into(destination)
        }
        if (fixMacInstallName.get()) {
            val dylib = destination.file("lib/libpdfium.dylib").get().asFile.absolutePath
            execOperations.exec { commandLine("install_name_tool", "-id", "@rpath/libpdfium.dylib", dylib) }
            // install_name_tool invalidates the signature (mandatory on arm64): re-sign ad hoc
            execOperations.exec { commandLine("codesign", "--force", "--sign", "-", dylib) }
        }
    }
}

val pdfiumProperties = Properties().apply {
    load(StringReader(providers.fileContents(layout.projectDirectory.file("native/pdfium/pdfium.properties")).asText.get()))
}
val pdfiumVersion: String = pdfiumProperties.getProperty("version")
val pdfiumBuildDir = layout.buildDirectory.dir("pdfium")
val isMacHost = System.getProperty("os.name").lowercase().contains("mac")

/** pdfium-binaries package name -> resource folder of JvmNativeLibraries.platformFolder */
val pdfiumDesktopPlatforms = mapOf(
    "mac-arm64" to "darwin-aarch64",
    "mac-x64" to "darwin-x86_64",
    "linux-x64" to "linux-x86_64",
    "linux-arm64" to "linux-aarch64",
    "win-x64" to "windows-x86_64",
    "win-arm64" to "windows-aarch64",
)
val pdfiumHostPackage: String = run {
    val os = System.getProperty("os.name").lowercase()
    val arch = System.getProperty("os.arch").lowercase()
    val cpu = if (arch.contains("aarch64") || arch.contains("arm64")) "arm64" else "x64"
    when {
        os.contains("mac") -> "mac-$cpu"
        os.contains("win") -> "win-$cpu"
        else -> "linux-$cpu"
    }
}
val pdfiumDesktopPackages: List<String> =
    if (providers.gradleProperty("pageboard.pdfium.desktop").orNull == "all") pdfiumDesktopPlatforms.keys.toList()
    else listOf(pdfiumHostPackage)
val pdfiumAndroidPackages = listOf("android-arm", "android-arm64", "android-x64")
val pdfiumIosPackages = listOf("ios-device-arm64", "ios-simulator-arm64")

val extractPdfiumTasks = (pdfiumDesktopPlatforms.keys + pdfiumAndroidPackages + pdfiumIosPackages).associateWith { pkg ->
    val sha256 = pdfiumProperties.getProperty("sha256.$pkg")
        ?: throw GradleException("Missing sha256.$pkg in native/pdfium/pdfium.properties")
    val download = tasks.register<DownloadVerifiedFile>("downloadPdfium-$pkg") {
        group = "pdfium"
        description = "Downloads and verifies pdfium-$pkg.tgz (chromium/$pdfiumVersion)"
        url.set("https://github.com/bblanchon/pdfium-binaries/releases/download/chromium%2F$pdfiumVersion/pdfium-$pkg.tgz")
        this.sha256.set(sha256)
        destination.set(pdfiumBuildDir.map { it.file("downloads/$pdfiumVersion/pdfium-$pkg.tgz") })
    }
    tasks.register<ExtractPdfium>("extractPdfium-$pkg") {
        group = "pdfium"
        description = "Extracts pdfium-$pkg into build/pdfium/$pkg"
        archive.set(download.flatMap { it.destination })
        fixMacInstallName.set(pkg.startsWith("mac-") && isMacHost)
        destination.set(pdfiumBuildDir.map { it.dir(pkg) })
    }
}

tasks.register("preparePdfiumDesktop") {
    group = "pdfium"
    description = "Extracts the PDFium packages of the desktop platforms: ${pdfiumDesktopPackages.joinToString()}"
    dependsOn(pdfiumDesktopPackages.map { extractPdfiumTasks.getValue(it) })
}

tasks.register<Sync>("preparePdfiumJvmResources") {
    group = "pdfium"
    description = "Collects libpdfium and its licenses as resources of the desktop JVM artifacts"
    pdfiumDesktopPackages.forEach { pkg ->
        val extract = extractPdfiumTasks.getValue(pkg)
        val platformFolder = pdfiumDesktopPlatforms.getValue(pkg)
        from(extract.flatMap { it.destination }) {
            include("lib/libpdfium.dylib", "lib/libpdfium.so", "bin/pdfium.dll", "LICENSE", "licenses/**")
            eachFile {
                path = when {
                    name == "LICENSE" -> "native/$platformFolder/PDFIUM_LICENSE.txt"
                    path.startsWith("licenses/") -> "native/$platformFolder/$path"
                    else -> "native/$platformFolder/$name"
                }
            }
            includeEmptyDirs = false
        }
    }
    into(pdfiumBuildDir.map { it.dir("jvmResources") })
}

// =====================================================================================
// whisper.cpp: source of the release, downloaded and verified (native/whisper/whisper.properties),
// built with the desktop JNI libraries (speech recognition of the lecture assistant)
// =====================================================================================
val whisperProperties = Properties().apply {
    load(StringReader(providers.fileContents(layout.projectDirectory.file("native/whisper/whisper.properties")).asText.get()))
}
val whisperVersion: String = whisperProperties.getProperty("version")
val whisperBuildDir = layout.buildDirectory.dir("whisper")

val downloadWhisperSource = tasks.register<DownloadVerifiedFile>("downloadWhisperSource") {
    group = "whisper"
    description = "Downloads and verifies the source of whisper.cpp $whisperVersion"
    url.set("https://github.com/ggml-org/whisper.cpp/archive/refs/tags/v$whisperVersion.tar.gz")
    sha256.set(whisperProperties.getProperty("sha256"))
    destination.set(whisperBuildDir.map { it.file("downloads/whisper.cpp-$whisperVersion.tar.gz") })
}

val extractWhisperSource = tasks.register<Sync>("extractWhisperSource") {
    group = "whisper"
    description = "Extracts the source of whisper.cpp $whisperVersion into build/whisper/src"
    from(downloadWhisperSource.map { tarTree(resources.gzip(it.destination.get().asFile)) })
    into(whisperBuildDir.map { it.dir("src") })
}
val whisperSourceDir = whisperBuildDir.map { it.dir("src/whisper.cpp-$whisperVersion") }

// =====================================================================================
// Audio codecs: the sources of libopus (native/opus/opus.properties) and vo-aacenc
// (native/aac/aac.properties), downloaded and verified, built with the native libraries of every
// platform (the lecture recordings, their export as AAC)
// =====================================================================================
fun audioCodecSource(name: String, archiveName: (String) -> String, url: (String) -> String): Pair<String, Provider<Directory>> {
    val properties = Properties().apply {
        load(StringReader(providers.fileContents(layout.projectDirectory.file("native/$name/$name.properties")).asText.get()))
    }
    val version: String = properties.getProperty("version")
    val buildDir = layout.buildDirectory.dir(name)
    val label = name.replaceFirstChar { it.uppercase() }
    val download = tasks.register<DownloadVerifiedFile>("download${label}Source") {
        group = "audio"
        description = "Downloads and verifies the source of ${archiveName(version)}"
        this.url.set(url(version))
        sha256.set(properties.getProperty("sha256"))
        destination.set(buildDir.map { it.file("downloads/${archiveName(version)}.tar.gz") })
    }
    tasks.register<Sync>("extract${label}Source") {
        group = "audio"
        description = "Extracts the source of ${archiveName(version)} into build/$name/src"
        from(download.map { tarTree(resources.gzip(it.destination.get().asFile)) })
        into(buildDir.map { it.dir("src") })
    }
    return version to buildDir.map { it.dir("src/${archiveName(version)}") }
}
val (opusVersion, opusSourceDir) = audioCodecSource("opus", { "opus-$it" }) { "https://downloads.xiph.org/releases/opus/opus-$it.tar.gz" }
val (aacVersion, aacSourceDir) = audioCodecSource("aac", { "vo-aacenc-$it" }) { "https://github.com/mstorsjo/vo-aacenc/archive/refs/tags/v$it.tar.gz" }

// =====================================================================================
// Desktop JVM native engines (Google Ink, MicroTeX, PDFium bridge, whisper.cpp bridge): JNI
// libraries built by native/scripts/build_desktop.sh into
// build/nativeLibs/jvm/<module>/native/<platform>/, added to the jvmMain resources of
// :pageboard-ink, :pageboard-canvas (trackpad of macOS), :pageboard-latex, :pageboard-pdf and :pageboard-lecture.
//   -Ppageboard.desktop.platform=<platform>  platform to build (default: the host; macOS hosts can
//                                           also build the other darwin architecture)
//   -Ppageboard.native.prebuilt=true         skip the build: build/nativeLibs/jvm already holds the
//                                           libraries of every platform (CI release job)
// =====================================================================================
val desktopPlatform: String = providers.gradleProperty("pageboard.desktop.platform").orNull
    ?: pdfiumDesktopPlatforms.getValue(pdfiumHostPackage)
val desktopPdfiumPackage: String = pdfiumDesktopPlatforms.entries.firstOrNull { it.value == desktopPlatform }?.key
    ?: throw GradleException("Unknown desktop platform '$desktopPlatform': one of ${pdfiumDesktopPlatforms.values}")
val nativeLibsPrebuilt = providers.gradleProperty("pageboard.native.prebuilt").orNull == "true"

/**
 * The bash that runs build_desktop.sh. On Windows it is the one of Git for Windows, found next to
 * the `git` of the PATH: the `bash` Windows finds first is the WSL launcher of System32, which
 * would run the script in Linux.
 */
val desktopBash: String = if (!System.getProperty("os.name").lowercase().startsWith("windows")) "bash" else {
    System.getenv("PATH").orEmpty().split(File.pathSeparator)
        .map { File(it, "git.exe") }
        .firstOrNull { it.isFile }
        ?.let { git -> generateSequence(git.parentFile) { it.parentFile }.take(3).map { File(it, "bin/bash.exe") }.firstOrNull { it.isFile } }
        ?.absolutePath
        ?: "bash"
}

tasks.register<Exec>("buildDesktopNativeLibs") {
    group = "native"
    description = "Builds the Google Ink, MicroTeX, PDFium, whisper.cpp, iroh, trackpad and PencilKit (macOS) and ink recognizer (Windows) bridge JNI libraries for $desktopPlatform"
    val prebuilt = nativeLibsPrebuilt
    onlyIf { !prebuilt }
    val pdfium = extractPdfiumTasks.getValue(desktopPdfiumPackage)
    if (!prebuilt) dependsOn(pdfium, extractWhisperSource, "extractOpusSource", "extractAacSource")
    inputs.files(
        fileTree(nativeSourcesDir) {
            include("CMakeLists.txt", "bridges/**", "tex/src/**", "tex/port/**", "ink/ink/**", "ink/LICENSE", "external/**", "scripts/build_desktop.sh", "scripts/build_pencilkit.sh")
            include("iroh-bridge/**")
            exclude("build/**", "iroh-bridge/target/**")
        }
    ).withPropertyName("nativeSources").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.property("platform", desktopPlatform)
    inputs.property("whisperVersion", whisperVersion)
    inputs.property("opusVersion", opusVersion)
    inputs.property("aacVersion", aacVersion)
    inputs.property("pdfium", "$pdfiumVersion/$desktopPdfiumPackage")
    inputs.property("appleToolchain", appleToolchainVersion())
    outputs.cacheIf { true }
    listOf("pageboard-ink", "pageboard-canvas", "pageboard-latex", "pageboard-pdf", "pageboard-lecture", "pageboard-sync-iroh", "pageboard-handwriting-pencilkit", "pageboard-handwriting-windows").forEach { module ->
        outputs.dir(layout.buildDirectory.dir("nativeLibs/jvm/$module/native/$desktopPlatform")).withPropertyName(module)
    }
    environment("PAGEBOARD_PDFIUM_DIR", pdfiumBuildDir.get().dir(desktopPdfiumPackage).asFile.absolutePath)
    environment("PAGEBOARD_WHISPER_DIR", whisperSourceDir.get().asFile.absolutePath)
    environment("PAGEBOARD_OPUS_DIR", opusSourceDir.get().asFile.absolutePath)
    environment("PAGEBOARD_AAC_DIR", aacSourceDir.get().asFile.absolutePath)
    environment("PAGEBOARD_RUST_DIR", rustTargetDirectory.absolutePath)
    // JNI headers of the JDK running Gradle
    environment("JAVA_HOME", System.getProperty("java.home"))
    workingDir(nativeSourcesDir)
    commandLine(desktopBash, "scripts/build_desktop.sh", desktopPlatform)
}

tasks.register("preparePdfiumAndroid") {
    group = "pdfium"
    description = "Extracts the PDFium packages of the Android ABIs"
    dependsOn(pdfiumAndroidPackages.map { extractPdfiumTasks.getValue(it) })
}

tasks.register<Exec>("assemblePdfiumXcframework") {
    group = "pdfium"
    description = "Wraps the iOS PDFium dylibs into build/pdfium/PDFium.xcframework"
    val macHost = isMacHost
    onlyIf { macHost }
    val packageDirs = pdfiumIosPackages.map { pkg -> extractPdfiumTasks.getValue(pkg).flatMap { it.destination } }
    inputs.files(packageDirs).withPropertyName("packages").withPathSensitivity(PathSensitivity.RELATIVE)
    inputs.file("native/scripts/make_pdfium_xcframework.sh").withPropertyName("script")
    val output = pdfiumBuildDir.map { it.dir("PDFium.xcframework") }
    outputs.dir(output).withPropertyName("xcframework")
    commandLine(
        listOf("bash", "native/scripts/make_pdfium_xcframework.sh", pdfiumVersion, output.get().asFile.absolutePath) +
            pdfiumIosPackages.map { pdfiumBuildDir.get().dir(it).asFile.absolutePath }
    )
}

tasks.register<Exec>("embedPdfiumForXcode") {
    group = "pdfium"
    description = "Embeds PDFium.framework into the iOS app being built (run by the Xcode build phase)"
    dependsOn("assemblePdfiumXcframework")
    commandLine("bash", "native/scripts/embed_framework_xcode.sh", pdfiumBuildDir.get().dir("PDFium.xcframework").asFile.absolutePath, "PDFium")
}

// =====================================================================================
// LiteRT-LM on iOS: CLiteRTLM.xcframework of the release (native/litertlm/litertlm.properties),
// downloaded, verified and extracted into build/litertlm/. pageboard-ml-litert opens it at run time
// (dlopen): the iOS applications embed it, the iOS tests of the module find it by their rpath.
// =====================================================================================
val liteRtLmProperties = Properties().apply {
    load(StringReader(providers.fileContents(layout.projectDirectory.file("native/litertlm/litertlm.properties")).asText.get()))
}
val liteRtLmVersion: String = liteRtLmProperties.getProperty("version")
val liteRtLmBuildDir = layout.buildDirectory.dir("litertlm")

val downloadLiteRtLm = tasks.register<DownloadVerifiedFile>("downloadLiteRtLmXcframework") {
    group = "litertlm"
    description = "Downloads and verifies CLiteRTLM.xcframework.zip of LiteRT-LM $liteRtLmVersion"
    url.set("https://github.com/google-ai-edge/LiteRT-LM/releases/download/v$liteRtLmVersion/CLiteRTLM.xcframework.zip")
    sha256.set(liteRtLmProperties.getProperty("sha256"))
    destination.set(liteRtLmBuildDir.map { it.file("downloads/$liteRtLmVersion/CLiteRTLM.xcframework.zip") })
}

tasks.register<Exec>("prepareLiteRtLmXcframework") {
    group = "litertlm"
    description = "Extracts build/litertlm/CLiteRTLM.xcframework (device and simulator)"
    val macHost = isMacHost
    onlyIf { macHost }
    val archive = downloadLiteRtLm.flatMap { it.destination }
    inputs.file(archive).withPropertyName("archive")
    val output = liteRtLmBuildDir.map { it.dir("CLiteRTLM.xcframework") }
    outputs.dir(output).withPropertyName("xcframework")
    // ditto keeps the symbolic links and the attributes of the frameworks
    commandLine("bash", "-c", "rm -rf \"$1\" && ditto -x -k \"$0\" \"$(dirname \"$1\")\"", archive.get().asFile.absolutePath, output.get().asFile.absolutePath)
}

tasks.register<Exec>("embedLiteRtLmForXcode") {
    group = "litertlm"
    description = "Embeds CLiteRTLM.framework into the iOS app being built (run by the Xcode build phase)"
    dependsOn("prepareLiteRtLmXcframework")
    commandLine("bash", "native/scripts/embed_framework_xcode.sh", liteRtLmBuildDir.get().dir("CLiteRTLM.xcframework").asFile.absolutePath, "CLiteRTLM")
}
