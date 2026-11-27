// The bill of materials of the libraries: every module published, at the version of this build,
// so that an application names the version once (docs/plans/release-builds.md)
plugins {
    `java-platform`
    id("pageboard.publish")
}

description = "The versions of every Pageboard library, aligned: import it as a platform and name the libraries without a version."

// The coordinates of every library (gradle.properties, read by the publication)
val libraryGroup: String = providers.gradleProperty("GROUP").get()
val libraryVersion: String = providers.gradleProperty("VERSION_NAME").get()

// Every project that publishes, as it is configured: a new library is in the BOM without a line here
rootProject.subprojects.filter { it != project }.forEach { library ->
    library.pluginManager.withPlugin("pageboard.publish") {
        dependencies.constraints.add("api", "$libraryGroup:${library.name}:$libraryVersion")
    }
}
