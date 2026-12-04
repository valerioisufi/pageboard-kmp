/** What changed in the module [name] since it was last published. */
data class ModuleChange(
    val name: String,
    /** The version it was last published at, null for a module never published. */
    val publishedAt: String?,
    /** The modules it is built on, named by its own build. */
    val dependencies: Set<String>,
    /** Its sources that changed, native ones included. */
    val sources: List<String>,
    /** What changed in its public API that breaks the modules built on it. */
    val breaks: List<ApiBreak>
)

/**
 * The modules a release has to publish and why, and what is wrong with the ones chosen for it (GRASP
 * Pure Fabrication): no Gradle, no git, no network here.
 *
 * [brokenBy] says which modules use what breaks in the one given, null when it is not known: all those
 * that use it, then.
 */
class ReleasePlan(changes: Collection<ModuleChange>, private val brokenBy: (String) -> Set<String>? = { null }) {
    private val modules = changes.associateBy { it.name }

    /** The modules to publish, each with the reason. */
    val needed: Map<String, String> = buildMap {
        for (module in modules.values) {
            if (module.publishedAt == null) put(module.name, "never published")
            else if (module.sources.isNotEmpty()) put(module.name, "its sources changed (${module.sources.size} files since ${module.publishedAt})")
        }
        for (module in modules.values.filter { it.breaks.isNotEmpty() }) {
            for (user in brokenUsersOf(module.name)) if (user !in this) put(user, "it uses what breaks in the public API of ${module.name}")
        }
    }.toSortedMap()

    /** The modules a module is built on, directly or through another. */
    fun dependenciesOf(module: String): Set<String> = closure(module) { modules[it]?.dependencies.orEmpty() }

    /** The modules built on a module, directly or through another. */
    fun usersOf(module: String): Set<String> = closure(module) { used -> modules.values.filter { used in it.dependencies }.map { it.name } }

    /** The modules that use what breaks in the public API of a module. */
    private fun brokenUsersOf(module: String): Set<String> = usersOf(module).let { users -> brokenBy(module)?.intersect(users) ?: users }

    /** Why a release of the modules [chosen] would not work: empty when it does. */
    fun problems(chosen: Set<String>): List<String> = buildList {
        for (module in (chosen - modules.keys).sorted()) add("$module is not a module of this build")
        val late = needed.keys - chosen
        for (module in chosen.sorted()) {
            for (missing in (dependenciesOf(module) intersect late).sorted()) {
                add("$module is built on $missing, which has to be published with it: ${needed.getValue(missing)}")
            }
        }
        for (module in chosen.sorted().mapNotNull { modules[it] }.filter { it.breaks.isNotEmpty() }) {
            for (user in (brokenUsersOf(module.name) - chosen).sorted()) {
                add("${module.name} breaks its public API, and $user, which uses what breaks, is not published: ${module.breaks.first().text}")
            }
        }
        for (pair in NativeSources.pairs) {
            val changed = pair.filter { module -> modules[module]?.sources.orEmpty().any { it.startsWith("native/") } }
            val missing = changed.filter { it !in chosen }
            if (missing.isNotEmpty() && missing.size < changed.size) {
                add("${changed.joinToString(" and ")} share native sources that changed: ${missing.joinToString()} has to be published too")
            }
        }
    }

    private fun closure(start: String, next: (String) -> Collection<String>): Set<String> {
        val seen = mutableSetOf<String>()
        val queue = ArrayDeque(next(start))
        while (queue.isNotEmpty()) {
            val module = queue.removeFirst()
            if (seen.add(module)) queue += next(module)
        }
        return seen - start
    }
}

/** Which modules hold what is built from `native/` (GRASP Information Expert). */
internal object NativeSources {
    private val owners: List<Pair<Regex, List<String>>> = listOf(
        Regex("native/(bridges/ink/.*|ink/.*|external/.*)") to listOf("pageboard-ink", "pageboard-native-ink"),
        Regex("native/tex/.*") to listOf("pageboard-latex", "pageboard-native-tex"),
        Regex("native/(bridges/pdfium/.*|pdfium/.*)") to listOf("pageboard-pdf", "pageboard-native-pdfium"),
        Regex("native/(bridges/audio/.*|opus/.*|aac/.*)") to listOf("pageboard-lecture", "pageboard-native-audio"),
        Regex("native/iroh-bridge/.*") to listOf("pageboard-sync-iroh", "pageboard-native-iroh"),
        Regex("native/(bridges/lecture/.*|whisper/.*)") to listOf("pageboard-lecture"),
        Regex("native/(bridges/canvas/.*|scripts/build_touch_observer.*)") to listOf("pageboard-canvas"),
        Regex("native/bridges/windows-ink/.*") to listOf("pageboard-handwriting-windows"),
        Regex("native/(bridges/pencilkit/.*|scripts/build_pencilkit.*)") to listOf("pageboard-handwriting-pencilkit"),
        // Not in a library: an application embeds it
        Regex("native/litertlm/.*") to emptyList()
    )

    /** The modules that hold [path], null when it is not known whose it is (every module's, then). */
    fun ownersOf(path: String): List<String>? = owners.firstOrNull { (pattern, _) -> pattern.matches(path) }?.second

    /** The modules whose native code on Android is in another one. */
    val pairs: List<List<String>> = owners.map { it.second }.filter { it.size == 2 }
}

/** Where the paths changed between two commits belong. */
internal class ChangedPaths(paths: Collection<String>, moduleDirs: Map<String, String>) {
    constructor(paths: Collection<String>, modules: Set<String>) : this(paths, modules.associateWith { it })

    /** The sources published that changed, for each module. */
    val ofModules: Map<String, List<String>>

    /** What every module is built with, and changed. */
    val shared: List<String>

    init {
        val owned = mutableMapOf<String, MutableList<String>>()
        val common = mutableListOf<String>()
        val dirEntries = moduleDirs.entries.sortedByDescending { it.value.length }
        val modules = moduleDirs.keys
        for (path in paths.sorted()) {
            val match = dirEntries.firstOrNull { (_, dir) -> path.startsWith("$dir/") }
                ?.let { it.key to path.removePrefix("${it.value}/") }
                ?: moduleDirs.keys.firstOrNull { module -> path.startsWith("$module/") }
                    ?.let { it to path.removePrefix("$it/") }
            when {
                match != null -> if (isPublished(match.second)) owned.getOrPut(match.first) { mutableListOf() } += path
                path.startsWith("native/") -> {
                    if (NOT_BUILT.none { it.containsMatchIn(path) }) {
                        val owners = NativeSources.ownersOf(path)
                        if (owners == null) common += path else owners.filter { it in modules }.forEach { owned.getOrPut(it) { mutableListOf() } += path }
                    }
                }
                path.startsWith("build-logic/") && "/src/test/" !in path || path in SHARED -> common += path
            }
        }
        ofModules = owned
        shared = common
    }

    private companion object {
        /** What is in the directory of a module and not in what it publishes. */
        val UNPUBLISHED = listOf(Regex("^src/[^/]*Test/"), Regex("^api/"), Regex("^screenshots/"), Regex("^Module\\.md$"))
        val NOT_BUILT = listOf(Regex("^native/iroh-bridge/tests/"), Regex("\\.md$"), Regex("^native/scripts/(embed_framework_xcode|make_pdfium_xcframework|check_linux_libraries)"))
        val SHARED = setOf("build.gradle.kts", "settings.gradle.kts", "gradle/libs.versions.toml", "LICENSE", "THIRD_PARTY_LICENSES.md")

        fun isPublished(path: String): Boolean = UNPUBLISHED.none { it.containsMatchIn(path) }
    }
}

/**
 * Turns `git diff --name-status -M` lines into the changed paths, dropping 100%-identical directory
 * moves from `<module>/` to `<moduleDirs[module]>/` or from `native/bridge/` to `native/bridges/`.
 */
internal fun filterPureMoves(nameStatusLines: List<String>, moduleDirs: Map<String, String>): List<String> = buildList {
    for (line in nameStatusLines) {
        if (line.isBlank()) continue
        val parts = line.split('\t')
        val status = parts[0]
        when {
            status == "R100" && parts.size >= 3 -> {
                val oldPath = parts[1]
                val newPath = parts[2]
                val pureModuleMove = moduleDirs.any { (module, dir) ->
                    (oldPath.startsWith("$module/") && newPath == "$dir/${oldPath.removePrefix("$module/")}") ||
                        (oldPath.startsWith("$dir/") && newPath == "$module/${oldPath.removePrefix("$dir/")}")
                }
                val pureBridgeMove = oldPath.startsWith("native/bridge/") &&
                    newPath.startsWith("native/bridges/") &&
                    oldPath.substringAfterLast('/') == newPath.substringAfterLast('/')
                if (!pureModuleMove && !pureBridgeMove) add(newPath)
            }
            (status.startsWith("R") || status.startsWith("C")) && parts.size >= 3 -> add(parts[2])
            parts.size >= 2 -> add(parts[1])
        }
    }
}

/**
 * The last release before [version], among the tags of the repository: the highest number under its
 * own, candidates apart. Null when there is none.
 */
internal fun releaseBefore(version: String, tags: Collection<String>): String? {
    val limit = numbers(version.substringBefore('-')) ?: return null
    return tags.mapNotNull { it.removePrefix(RELEASE_TAG).takeIf { name -> name != it } }
        .mapNotNull { name -> numbers(name)?.let { name to it } }
        .filter { (_, parts) -> ORDER.compare(parts, limit) < 0 }
        .maxWithOrNull(compareBy(ORDER) { it.second })?.first
}

internal const val RELEASE_TAG = "pageboard-v"

private val ORDER = compareBy<List<Int>>({ it[0] }, { it[1] }, { it[2] })

private fun numbers(version: String): List<Int>? = version.split('.').map { it.toIntOrNull() ?: return null }.takeIf { it.size == 3 }
