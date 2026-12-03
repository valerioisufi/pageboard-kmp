import org.gradle.api.GradleException
import org.gradle.api.Project

/** The Android ABIs of a release, and of a debug build unless the machine asks for less. */
val ANDROID_ABIS: List<String> = listOf("arm64-v8a", "armeabi-v7a", "x86_64")

/**
 * The ABIs of the debug builds: the Gradle property `pageboard.android.debug.abis`, as a workflow
 * passes it (the runners have no `local.properties`), else `android.debug.abis` in
 * `local.properties`, names separated by commas, else [ANDROID_ABIS].
 */
fun Project.debugAbis(): List<String> {
    val (source, configured) = providers.gradleProperty("pageboard.android.debug.abis").orNull
        ?.takeIf { it.isNotBlank() }?.let { "pageboard.android.debug.abis" to it }
        ?: localProperty("android.debug.abis")?.let { "android.debug.abis in local.properties" to it }
        ?: return ANDROID_ABIS
    val abis = configured.split(',').map { it.trim() }.filter { it.isNotEmpty() }
    val unknown = abis - ANDROID_ABIS.toSet()
    if (abis.isEmpty() || unknown.isNotEmpty()) {
        throw GradleException("$source is '$configured': names among $ANDROID_ABIS")
    }
    return abis
}
