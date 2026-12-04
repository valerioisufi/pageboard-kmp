import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import org.gradle.api.GradleException

class ReleasePlanTest {
    /** model <- store <- sync, and store <- search. */
    private fun plan(changed: Set<String> = emptySet(), breaking: Set<String> = emptySet(), new: Set<String> = emptySet(), brokenBy: (String) -> Set<String>? = { null }): ReleasePlan {
        val dependencies = mapOf("model" to emptySet(), "store" to setOf("model"), "sync" to setOf("store"), "search" to setOf("store"))
        return ReleasePlan(dependencies.map { (name, uses) ->
            ModuleChange(
                name, if (name in new) null else "0.1.0", uses,
                if (name in changed) listOf("$name/src/commonMain/A.kt") else emptyList(),
                if (name in breaking) listOf(ApiBreak("gone: fun a()", BrokenPart.Unknown)) else emptyList()
            )
        }, brokenBy)
    }

    @Test
    fun nothingChangedNeedsNothing() = assertEquals(emptySet(), plan().needed.keys)

    @Test
    fun aFixNeedsItsModuleAlone() = assertEquals(setOf("model"), plan(changed = setOf("model")).needed.keys)

    @Test
    fun aBreakNeedsEveryModuleThatUsesIt() =
        assertEquals(setOf("model", "store", "sync", "search"), plan(changed = setOf("model"), breaking = setOf("model")).needed.keys)

    @Test
    fun aBreakNeedsOnlyTheModulesThatUseWhatBreaks() {
        val plan = plan(changed = setOf("model"), breaking = setOf("model")) { setOf("sync") }
        assertEquals(setOf("model", "sync"), plan.needed.keys)
        assertEquals(emptyList(), plan.problems(setOf("model", "sync")))
        assertEquals(1, plan.problems(setOf("model")).size)
    }

    @Test
    fun aModuleNeverPublishedIsNeeded() = assertEquals(setOf("sync"), plan(new = setOf("sync")).needed.keys)

    @Test
    fun aChangeNobodyUsesMayWait() {
        val plan = plan(changed = setOf("sync", "search"))
        assertEquals(emptyList(), plan.problems(setOf("sync")))
    }

    @Test
    fun aModuleIsNotPublishedOnOneThatWaits() {
        val problems = plan(changed = setOf("model", "sync")).problems(setOf("sync"))
        assertEquals(1, problems.size)
        assertTrue("sync is built on model" in problems.single())
    }

    @Test
    fun aBreakIsNotPublishedWithoutTheModulesThatUseIt() {
        val plan = plan(changed = setOf("store"), breaking = setOf("store"))
        assertEquals(1, plan.problems(setOf("store", "sync")).size)
        assertEquals(emptyList(), plan.problems(setOf("store", "sync", "search")))
    }

    @Test
    fun aModuleAddedByHandIsFine() = assertEquals(emptyList(), plan().problems(setOf("model")))

    @Test
    fun aNameThatIsNoModuleIsAProblem() = assertEquals(1, plan().problems(setOf("modle")).size)

    @Test
    fun theTwoHalvesOfANativeLibraryGoTogether() {
        val changes = listOf("pageboard-ink", "pageboard-native-ink").map { ModuleChange(it, "0.1.0", emptySet(), listOf("native/bridges/ink/ink_bridge.cpp"), emptyList()) }
        assertEquals(1, ReleasePlan(changes).problems(setOf("pageboard-ink")).size)
        assertEquals(emptyList(), ReleasePlan(changes).problems(setOf("pageboard-ink", "pageboard-native-ink")))
    }

    @Test
    fun thePathsThatArePublished() {
        val paths = ChangedPaths(
            listOf(
                "pageboard-ink/src/commonMain/kotlin/A.kt", "pageboard-ink/src/commonTest/kotlin/B.kt", "pageboard-ink/src/jvmTest/C.kt",
                "pageboard-ink/Module.md", "pageboard-ink/api/pageboard-ink.klib.api", "pageboard-canvas/build.gradle.kts",
                "native/bridges/ink/ink_bridge.cpp", "native/iroh-bridge/tests/a.rs", "native/CMakeLists.txt", "native/litertlm/litertlm.properties",
                "build-logic/convention/src/main/kotlin/A.kt", "build-logic/convention/src/test/kotlin/B.kt", "docs/a.md", "pencilnotes/shared/A.kt"
            ),
            setOf("pageboard-ink", "pageboard-canvas", "pageboard-native-ink", "pageboard-sync-iroh")
        )
        assertEquals(
            mapOf(
                "pageboard-ink" to listOf("native/bridges/ink/ink_bridge.cpp", "pageboard-ink/src/commonMain/kotlin/A.kt"),
                "pageboard-native-ink" to listOf("native/bridges/ink/ink_bridge.cpp"),
                "pageboard-canvas" to listOf("pageboard-canvas/build.gradle.kts")
            ),
            paths.ofModules
        )
        assertEquals(listOf("build-logic/convention/src/main/kotlin/A.kt", "native/CMakeLists.txt"), paths.shared)
    }

    @Test
    fun pureDirectoryMovesAreIgnored() {
        val dirs = mapOf("pageboard-ink" to "libraries/pageboard-ink", "pageboard-canvas" to "libraries/pageboard-canvas")
        val kept = filterPureMoves(
            listOf(
                "R100\tpageboard-ink/src/commonMain/kotlin/A.kt\tlibraries/pageboard-ink/src/commonMain/kotlin/A.kt",
                "R100\tnative/bridge/ink_bridge.cpp\tnative/bridges/ink/ink_bridge.cpp",
                "R095\tpageboard-canvas/src/commonMain/kotlin/B.kt\tlibraries/pageboard-canvas/src/commonMain/kotlin/B.kt",
                "R100\tpageboard-ink/src/commonMain/kotlin/Old.kt\tlibraries/pageboard-ink/src/commonMain/kotlin/Renamed.kt",
                "D\tpageboard-ink/src/commonMain/kotlin/Deleted.kt",
                "M\tlibraries/pageboard-canvas/build.gradle.kts"
            ),
            dirs
        )
        assertEquals(
            listOf(
                "libraries/pageboard-canvas/src/commonMain/kotlin/B.kt",
                "libraries/pageboard-ink/src/commonMain/kotlin/Renamed.kt",
                "pageboard-ink/src/commonMain/kotlin/Deleted.kt",
                "libraries/pageboard-canvas/build.gradle.kts"
            ),
            kept
        )
        val paths = ChangedPaths(kept, dirs)
        assertEquals(
            mapOf(
                "pageboard-canvas" to listOf(
                    "libraries/pageboard-canvas/build.gradle.kts",
                    "libraries/pageboard-canvas/src/commonMain/kotlin/B.kt"
                ),
                "pageboard-ink" to listOf(
                    "libraries/pageboard-ink/src/commonMain/kotlin/Renamed.kt",
                    "pageboard-ink/src/commonMain/kotlin/Deleted.kt"
                )
            ),
            paths.ofModules
        )
    }

    @Test
    fun theReleaseBefore() {
        val tags = listOf("pageboard-v0.1.0-rc.1", "pageboard-v0.1.0", "pageboard-v0.1.9", "pageboard-v0.1.10", "pageboard-v0.2.0", "pencilnotes-v3.0.0")
        assertEquals(null, releaseBefore("0.1.0", tags))
        assertEquals("0.1.0", releaseBefore("0.1.1-SNAPSHOT", tags))
        assertEquals("0.1.10", releaseBefore("0.1.11-rc.1", tags))
        assertEquals("0.1.10", releaseBefore("0.2.0", tags))
    }

    @Test
    fun theVersionsOfASnapshotAndOfARelease() {
        val file = "pageboard-sync=0.1.1\npageboard-model=0.1.0\n"
        val snapshot = ModuleVersions.parse("0.1.2-SNAPSHOT", file)
        assertEquals("0.1.2-SNAPSHOT", snapshot.of("pageboard-model"))
        assertEquals(emptySet(), snapshot.releasedModules)
        val release = ModuleVersions.parse("0.1.1", file)
        assertEquals("0.1.0", release.of("pageboard-model"))
        assertEquals("0.1.1", release.of("pageboard-bom"))
        assertEquals(setOf("pageboard-sync"), release.releasedModules)
        assertFailsWith<GradleException> { release.of("pageboard-new") }
    }
}
