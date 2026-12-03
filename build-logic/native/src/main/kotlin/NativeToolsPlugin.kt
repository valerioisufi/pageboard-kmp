import org.gradle.api.Plugin
import org.gradle.api.Project

/**
 * Does nothing: a build script that names it (`apply false`) can use the classes of this project.
 *
 * The root script needs them for its native tasks. It also loads the plugins of Kotlin and Android,
 * and the classes loaded beside them are part of the key of each of their tasks: with this project
 * alone there, a change of a convention plugin does not compile everything again
 * (docs/plans/ci-pr-wait.md).
 */
class NativeToolsPlugin : Plugin<Project> {
    override fun apply(target: Project) = Unit
}
