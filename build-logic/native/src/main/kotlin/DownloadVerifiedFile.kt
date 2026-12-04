import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.file.ArchiveOperations
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.FileSystemOperations
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.gradle.process.ExecOperations
import java.io.File
import java.io.StringReader
import java.net.URI
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.Properties
import javax.inject.Inject

/** Reads a properties file under `native/` lazily through Gradle's provider API. */
internal fun Project.nativeProperties(relativePath: String): Properties = Properties().apply {
    load(StringReader(providers.fileContents(layout.projectDirectory.file("native/$relativePath")).asText.get()))
}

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
