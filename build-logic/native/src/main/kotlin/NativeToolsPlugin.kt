import org.gradle.api.Plugin
import org.gradle.api.Project

/**
 * Exposes the native build helpers ([CargoBuild], [appleToolchainVersion], [localProperty]) to the
 * build scripts and, when applied to the root project, registers the root native download and build
 * tasks ([registerNativeBuildTasks]).
 *
 * Kept in its own project (`build-logic/native`) without `convention`, so edits to convention
 * plugins do not invalidate Kotlin and Android compilation tasks (docs/plans/ci-pr-wait.md).
 */
class NativeToolsPlugin : Plugin<Project> {
    override fun apply(target: Project) {
        if (target == target.rootProject) target.registerNativeBuildTasks()
    }
}
