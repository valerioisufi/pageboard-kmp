import org.gradle.api.Plugin
import org.gradle.api.Project

/** Registers the release tasks on the root project without loading the convention plugins there. */
class ReleaseToolsPlugin : Plugin<Project> {
    override fun apply(target: Project) {
        target.registerReleaseTasks()
    }
}
