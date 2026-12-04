// The bill of materials of the libraries: every module published, at the version that goes with this
// release (docs/plans/partial-releases.md), so that an application names one version, the one of the
// release (docs/plans/release-builds.md)
plugins {
    `java-platform`
    id("pageboard.publish")
}

description = "The versions of every Pageboard library, aligned: import it as a platform and name the libraries without a version."

// The coordinates of every library, as its publication reads them
val libraryGroup: String = providers.gradleProperty("GROUP").get()
val versions: ModuleVersions = moduleVersions()

// Every project that publishes, as it is configured: a new library is in the BOM without a line here
rootProject.subprojects.filter { it != project }.forEach { library ->
    library.pluginManager.withPlugin("pageboard.publish") {
        dependencies.constraints.add("api", "$libraryGroup:${library.name}:${versions.of(library.name)}")
    }
}
