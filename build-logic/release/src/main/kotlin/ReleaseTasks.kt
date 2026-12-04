import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.artifacts.ProjectDependency
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.provider.MapProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Delete
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.TaskAction
import org.gradle.api.tasks.UntrackedTask
import org.gradle.process.ExecOperations
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import javax.inject.Inject

/** The files and the size Maven Central accepts in a month, for an organization without a higher limit. */
private const val MONTH_FILES = 1000
private const val MONTH_BYTES = 80_000_000L

/** The repository of a directory the release is published to, to be looked at before it is uploaded. */
const val RELEASE_REPOSITORY = "ReleaseDirectory"

/** Where [RELEASE_REPOSITORY] is, in the build directory of the root. */
const val RELEASE_DIRECTORY = "release/repository"

/** What the tasks of a release know: the modules, their versions, and what git says changed in them. */
@UntrackedTask(because = "It reads git and Maven Central")
abstract class ReleaseTask : DefaultTask() {
    @get:Inject
    abstract val execOperations: ExecOperations

    @get:Internal
    abstract val repositoryRoot: DirectoryProperty

    /** What was published and has been read, kept for the next time. */
    @get:Internal
    abstract val downloads: DirectoryProperty

    /** The version of the build (`VERSION_NAME`). */
    @get:Input
    abstract val release: Property<String>

    @get:Input
    abstract val mavenGroup: Property<String>

    /** The modules, each with the ones it is built on. */
    @get:Input
    abstract val modules: MapProperty<String, Set<String>>

    /** The directory of each module relative to the repository root. */
    @get:Input
    abstract val moduleDirs: MapProperty<String, String>

    /** What changed since the last release, or the reason it cannot be known. */
    protected class Changes(val before: String, val modules: List<ModuleChange>, val shared: List<String>)

    private fun moduleDirAt(tag: String, module: String): String? =
        listOf(moduleDirs.get().getValue(module), module).distinct()
            .firstOrNull { gitOrNull("cat-file", "-e", "$tag:$it/build.gradle.kts") != null }

    protected fun changes(): Changes {
        val before = releaseBefore(release.get(), git("tag", "--list", "$RELEASE_TAG*").lines())
            ?: throw GradleException("No tag of a release before ${release.get()}: fetch the tags (git fetch --tags)")
        val names = modules.get().keys
        val dirs = moduleDirs.get()
        // 0.1.0 published every module of its time at one version, without the file
        val recorded = gitOrNull("show", "$RELEASE_TAG$before:$MODULE_VERSIONS")
        val published = if (recorded != null) ModuleVersions.parse(before, recorded).published.filterKeys { it in names }
        else names.filter { moduleDirAt("$RELEASE_TAG$before", it) != null }.associateWith { before }
        val changed = published.values.toSet().associateWith { version ->
            val lines = git("diff", "--name-status", "-M", "-l0", "$RELEASE_TAG$version").lines().filter { it.isNotBlank() }
            ChangedPaths(filterPureMoves(lines, dirs), dirs)
        }
        return Changes(
            before,
            names.sorted().map { name ->
                val version = published[name]
                ModuleChange(
                    name, version, modules.get().getValue(name),
                    changed[version]?.ofModules?.get(name).orEmpty(),
                    if (version == null) emptyList() else breaksOf(name, version)
                )
            },
            changed[before]?.shared.orEmpty()
        )
    }

    /** The modules to publish, with what breaks in the ones of [changes] looked for in the code published. */
    protected fun planOf(changes: Changes): ReleasePlan {
        val byName = changes.modules.associateBy { it.name }
        val uses = mutableMapOf<String, ApiUses>()
        fun usesOf(module: String) = uses.getOrPut(module) { ApiUses(archivesOf(byName.getValue(module)), iosSourcesOf(byName.getValue(module))) }
        val broken = mutableMapOf<String, Set<String>>()
        val everyUser = ReleasePlan(changes.modules)
        for (module in changes.modules.filter { it.breaks.isNotEmpty() }) {
            val users = everyUser.usersOf(module.name).filter { byName.getValue(it).publishedAt != null }
            val extends = extenders((users + module.name).map { usesOf(it) })
            val parts = module.breaks.map { it.part }.toSet()
            broken[module.name] = users.filterTo(mutableSetOf()) { user -> parts.any { usesOf(user).uses(it, extends) } }
        }
        return ReleasePlan(changes.modules) { broken[it] }
    }

    /** The compiled code of a module as it was published: its jar and its Android library, read and never run. */
    private fun archivesOf(module: ModuleChange): List<ByteArray> {
        val version = module.publishedAt ?: return emptyList()
        return listOf("jvm" to "jar", "android" to "aar").mapNotNull { (target, extension) ->
            val file = "${module.name}-$target-$version.$extension"
            val kept = downloads.get().file(file).asFile
            if (kept.isFile) return@mapNotNull kept.readBytes()
            val bytes = request("$CENTRAL/${mavenGroup.get().replace('.', '/')}/${module.name}-$target/$version/$file") ?: return@mapNotNull null
            val partial = File(kept.parentFile.apply { mkdirs() }, "$file.part")
            partial.writeBytes(bytes)
            partial.renameTo(kept)
            bytes
        }
    }

    /** The sources a module compiles for iOS alone, as they were published. */
    private fun iosSourcesOf(module: ModuleChange): String {
        val tag = RELEASE_TAG + (module.publishedAt ?: return "")
        val dir = moduleDirAt(tag, module.name) ?: return ""
        return git("ls-tree", "-r", "--name-only", tag, "--", "$dir/src").lines()
            .filter { path -> IOS_SOURCES.containsMatchIn(path) }
            .joinToString("\n") { git("show", "$tag:$it") }
    }

    /** What breaks in the public API of a module since the release [version]. */
    private fun breaksOf(module: String, version: String): List<ApiBreak> {
        val tag = "$RELEASE_TAG$version"
        val oldDir = moduleDirAt(tag, module) ?: return emptyList()
        val currentDir = moduleDirs.get().getValue(module)
        return git("ls-tree", "-r", "--name-only", tag, "--", "$oldDir/api").lines().filter { it.endsWith(".api") }.flatMap { path ->
            val relative = path.removePrefix("$oldDir/")
            val now = repositoryRoot.get().file("$currentDir/$relative").asFile
            apiBreaks(git("show", "$tag:$path"), if (now.isFile) now.readText() else "")
        }
    }

    /** The files of [module] at [version] on Maven Central and their size: null when it is not there. */
    protected fun onCentral(module: String, version: String): Pair<Int, Long>? {
        var files = 0
        var bytes = 0L
        for (artifact in listOf(module) + TARGETS.map { "$module-$it" }) {
            val listing = fetch("$CENTRAL/${mavenGroup.get().replace('.', '/')}/$artifact/$version/") ?: continue
            for (entry in LISTED.findAll(listing)) {
                files++
                bytes += entry.groupValues[1].toLong()
            }
        }
        return if (files == 0) null else files to bytes
    }

    private fun fetch(url: String): String? = request(url)?.toString(Charsets.UTF_8)

    /** What is at [url], null when there is nothing; tried again when the network or the server fails. */
    private fun request(url: String): ByteArray? {
        var failure = ""
        repeat(ATTEMPTS) { attempt ->
            try {
                val response = client.send(HttpRequest.newBuilder(URI(url)).timeout(Duration.ofSeconds(60)).build(), HttpResponse.BodyHandlers.ofByteArray())
                when (response.statusCode()) {
                    200 -> return response.body()
                    404 -> return null
                    else -> failure = "HTTP ${response.statusCode()}"
                }
            } catch (e: java.io.IOException) {
                failure = e.toString()
            }
            Thread.sleep(2_000L shl attempt)
        }
        throw GradleException("Maven Central does not answer for $url: $failure")
    }

    private fun git(vararg arguments: String): String =
        gitOrNull(*arguments) ?: throw GradleException("git ${arguments.joinToString(" ")} failed: fetch the history and the tags (git fetch --tags)")

    private fun gitOrNull(vararg arguments: String): String? {
        val output = ByteArrayOutputStream()
        val result = execOperations.exec {
            commandLine(listOf("git") + arguments)
            workingDir(repositoryRoot.get().asFile)
            standardOutput = output
            errorOutput = ByteArrayOutputStream()
            isIgnoreExitValue = true
        }
        return if (result.exitValue == 0) output.toString(Charsets.UTF_8) else null
    }

    protected fun megabytes(bytes: Long): String = "%.1f MB".format(java.util.Locale.ROOT, bytes / 1e6)

    private companion object {
        const val CENTRAL = "https://repo1.maven.org/maven2"
        const val ATTEMPTS = 5

        val client: HttpClient by lazy { HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build() }

        /** The source sets compiled for iOS and not for the JVM. */
        val IOS_SOURCES = Regex("""/src/(ios|apple|native)\w*Main/.*\.kt$""")

        /** The suffixes of the artifacts of the targets of a module. */
        val TARGETS = listOf("jvm", "android", "iosarm64", "iossimulatorarm64")

        /** A file in the listing of a directory of Maven Central, with its size. */
        val LISTED = Regex("""<a href="[^"/]+"[^\n]*?\s(\d+)\s*$""", RegexOption.MULTILINE)
    }
}

/** Says which modules changed since the last release, why each one has to be published, and what they take. */
@UntrackedTask(because = "It reads git and Maven Central")
abstract class ReleasePlanTask : ReleaseTask() {
    @TaskAction
    fun show() {
        val changes = changes()
        val plan = planOf(changes)
        val text = StringBuilder("The modules to publish since ${changes.before}:\n")
        var files = 8
        var bytes = 0L
        val byName = changes.modules.associateBy { it.name }
        for ((module, reason) in plan.needed) {
            val size = byName.getValue(module).publishedAt?.let { onCentral(module, it) }
            text.append("  $module: $reason").append(if (size == null) "\n" else " [${size.first} files, ${megabytes(size.second)}]\n")
            files += size?.first ?: 0
            bytes += size?.second ?: 0
        }
        if (plan.needed.isEmpty()) text.append("  none\n")
        else text.append("With the BOM about $files files and ${megabytes(bytes)} (a month takes $MONTH_FILES files and ${megabytes(MONTH_BYTES)}).\n")
        for (module in changes.modules.filter { it.breaks.isNotEmpty() }) {
            text.append("\nThe public API of ${module.name} breaks:\n")
            module.breaks.take(10).forEach { text.append("  ${it.text}\n") }
            if (module.breaks.size > 10) text.append("  and ${module.breaks.size - 10} more\n")
        }
        if (changes.shared.isNotEmpty()) {
            text.append("\nWhat every module is built with changed too; add a module by hand if it needs it:\n")
            changes.shared.forEach { text.append("  $it\n") }
        }
        logger.lifecycle(text.toString())
    }
}

/**
 * Checks the release chosen in [MODULE_VERSIONS] before it is uploaded: the modules fit together, the
 * others are on Maven Central, and it is not over what a month takes there.
 */
@UntrackedTask(because = "It reads git and Maven Central")
abstract class CheckReleaseTask : ReleaseTask() {
    /** The version of each module of the file. */
    @get:Input
    abstract val versions: MapProperty<String, String>

    /** The release, published to a directory. */
    @get:Internal
    abstract val directory: DirectoryProperty

    /** Whether a release over the limits goes on. */
    @get:Input
    abstract val overLimits: Property<Boolean>

    @TaskAction
    fun check() {
        val file = ModuleVersions(release.get(), versions.get())
        if (file.isSnapshot) throw GradleException("${release.get()} is not a release: set VERSION_NAME and the lines of $MODULE_VERSIONS")
        val chosen = file.releasedModules
        val problems = mutableListOf<String>()
        if (chosen.isEmpty()) problems += "no module of $MODULE_VERSIONS has the version ${release.get()}"
        for (module in (modules.get().keys - versions.get().keys).sorted()) problems += "$module has no line in $MODULE_VERSIONS"
        for (module in (versions.get().keys - modules.get().keys).sorted()) problems += "$module of $MODULE_VERSIONS is not a module of this build"
        val changes = changes()
        for (module in changes.modules) {
            val line = versions.get()[module.name] ?: continue
            if (line != release.get() && line != module.publishedAt) {
                problems += "${module.name} is at $line in $MODULE_VERSIONS: it was last published at ${module.publishedAt ?: "no version"}"
            }
        }
        problems += planOf(changes).problems(chosen)
        for ((module, version) in (versions.get().filterKeys { it in modules.get() } + (BOM to release.get())).toSortedMap()) {
            val there = onCentral(module, version) != null
            if (version == release.get() && there) problems += "$module $version is on Maven Central already: a version is published once"
            if (version != release.get() && !there) problems += "$module $version is not on Maven Central, and this release uses it"
        }

        val (files, bytes) = uploaded(directory.get().asFile)
        if (files > MONTH_FILES || bytes > MONTH_BYTES) {
            val over = "the release has $files files and ${megabytes(bytes)}: a month takes $MONTH_FILES files and ${megabytes(MONTH_BYTES)}"
            if (overLimits.get()) logger.warn("Over the limits of Maven Central, as asked: $over") else problems += "$over (-Ppageboard.release.overLimits=true to publish it anyway)"
        }
        if (problems.isNotEmpty()) throw GradleException("The release ${release.get()} cannot be published:\n" + problems.joinToString("\n") { "  $it" })
        logger.lifecycle(
            "The release ${release.get()} publishes ${(chosen + BOM).sorted().joinToString()}: $files files, ${megabytes(bytes)}. " +
                "What this month already published is in the Usage Center of the Portal."
        )
    }

    /** What is uploaded of [repository]: each file with its signature and two checksums, whether it is signed here or not. */
    private fun uploaded(repository: File): Pair<Int, Long> {
        val files = repository.walkTopDown().filter { it.isFile && "maven-metadata" !in it.name && it.extension !in ADDED }.toList()
        return files.size * 4 to files.sumOf { it.length() + ADDED_BYTES }
    }

    private companion object {
        val ADDED = setOf("asc", "md5", "sha1", "sha256", "sha512")

        /** A signature of an ed25519 key, an MD5 and a SHA-1. */
        const val ADDED_BYTES = 228L + 32 + 40
    }
}

/**
 * The tasks of a release, on the root project (docs/plans/partial-releases.md): `releasePlan`,
 * `publishReleaseToDirectory`, `checkRelease` and `publishRelease`.
 */
fun Project.registerReleaseTasks() {
    require(this == rootProject)
    val versions = moduleVersions()
    val libraries = subprojects.filter { it.name.startsWith("pageboard-") && it.name != BOM }
    val graph = provider { libraries.associate { it.name to it.modulesItIsBuiltOn() } }
    val rootDir = rootProject.layout.projectDirectory.asFile
    val dirs = provider { libraries.associate { it.name to it.projectDir.relativeTo(rootDir).invariantSeparatorsPath } }
    val releaseDirectory = layout.buildDirectory.dir(RELEASE_DIRECTORY)
    val published = (versions.releasedModules.filter { name -> libraries.any { it.name == name } } + BOM).map { ":$it" }

    fun ReleaseTask.configure() {
        group = "publishing"
        repositoryRoot.set(this@registerReleaseTasks.layout.projectDirectory)
        downloads.set(this@registerReleaseTasks.layout.buildDirectory.dir("release/central"))
        release.set(versions.release)
        mavenGroup.set(providers.gradleProperty("GROUP"))
        modules.set(graph)
        moduleDirs.set(dirs)
    }

    tasks.register("releasePlan", ReleasePlanTask::class.java) {
        configure()
        description = "Says which modules changed since the last release, and why each has to be published"
    }
    val clean = tasks.register("cleanReleaseDirectory", Delete::class.java) { delete(releaseDirectory) }
    subprojects {
        tasks.matching { it.name.endsWith("To${RELEASE_REPOSITORY}Repository") }.configureEach { dependsOn(clean) }
    }
    val toDirectory = tasks.register("publishReleaseToDirectory") {
        group = "publishing"
        description = "Publishes the modules of the release to build/$RELEASE_DIRECTORY"
        dependsOn(published.map { "$it:publishAllPublicationsTo${RELEASE_REPOSITORY}Repository" })
    }
    val check = tasks.register("checkRelease", CheckReleaseTask::class.java) {
        configure()
        description = "Checks that the modules of the release fit together and within the limits of Maven Central"
        this.versions.set(versions.published)
        directory.set(releaseDirectory)
        overLimits.set(providers.gradleProperty("pageboard.release.overLimits").map { it == "true" }.orElse(false))
        dependsOn(toDirectory)
        // The breaks are read from the dumps: they are the ones of these sources
        dependsOn(published.filter { it != ":$BOM" && project(it).file("api").isDirectory }.map { "$it:checkKotlinAbi" })
    }
    tasks.register("publishRelease") {
        group = "publishing"
        description = "Publishes the modules of the release on Maven Central (a candidate, -rc.N, is uploaded and not released)"
        // Uploaded at the end of a build that succeeds: not when the check fails
        dependsOn(check)
        val task = if ("-" in versions.release) "publishToMavenCentral" else "publishAndReleaseToMavenCentral"
        dependsOn(published.map { "$it:$task" })
    }
}

/** The modules the published sources of this one are built on. */
private fun Project.modulesItIsBuiltOn(): Set<String> = configurations
    .filter { DECLARED.matches(it.name) }
    .flatMap { it.dependencies.withType(ProjectDependency::class.java) }
    .map { it.path.removePrefix(":") }
    .filter { it != BOM && it != name }
    .toSet()

/** Where a module declares what it is built on: its source sets (not those of tests) or an Android library. */
private val DECLARED = Regex("""(\w+Main)?(Api|Implementation|RuntimeOnly|CompileOnly|api|implementation|runtimeOnly|compileOnly)""")
