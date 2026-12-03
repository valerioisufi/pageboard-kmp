import org.gradle.api.GradleException
import org.gradle.api.Project
import java.io.StringReader
import java.util.Properties

/** The module of the versions of all the others, published by every release. */
internal const val BOM = "pageboard-bom"

/** The version each module was last published at, from the root of the build. */
internal const val MODULE_VERSIONS = "gradle/module-versions.properties"

/**
 * The versions of the modules in a build of version [release] (GRASP Information Expert): a snapshot
 * gives its own to every module; a release gives its own to the BOM, and to each other module the
 * one of [published], which is the number of the release that last published it.
 */
class ModuleVersions(val release: String, val published: Map<String, String>) {
    /** Whether every module has the version of the build. */
    val isSnapshot: Boolean get() = release.endsWith("-SNAPSHOT")

    /** The modules this release publishes, the BOM apart: empty for a snapshot. */
    val releasedModules: Set<String>
        get() = if (isSnapshot) emptySet() else published.filterValues { it == release }.keys

    /** The version of [module], which fails for a module of a release without one. */
    fun of(module: String): String = when {
        isSnapshot || module == BOM -> release
        else -> published[module]
            ?: throw GradleException("$module has no version: add it to $MODULE_VERSIONS, with the number of the release that first publishes it")
    }

    companion object {
        /** The versions written in [text], a properties file. */
        fun parse(release: String, text: String): ModuleVersions {
            val properties = Properties().apply { load(StringReader(text)) }
            return ModuleVersions(release, properties.stringPropertyNames().associateWith { properties.getProperty(it).trim() })
        }
    }
}

/** The versions of the modules of this build. */
fun Project.moduleVersions(): ModuleVersions = ModuleVersions.parse(
    providers.gradleProperty("VERSION_NAME").get(),
    providers.fileContents(rootProject.layout.projectDirectory.file(MODULE_VERSIONS)).asText.get()
)
