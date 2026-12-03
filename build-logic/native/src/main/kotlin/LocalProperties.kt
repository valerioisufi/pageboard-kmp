import org.gradle.api.Project
import java.util.Properties

/** A setting of this machine in `local.properties`, null when it does not have it. */
fun Project.localProperty(name: String): String? {
    val local = rootProject.file("local.properties")
    if (!local.isFile) return null
    return Properties().apply { local.inputStream().use(::load) }.getProperty(name)?.takeIf { it.isNotBlank() }
}
