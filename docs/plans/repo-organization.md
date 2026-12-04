# Repository organization

The repository grew to 41 `pageboard-*` libraries, two applications (`pencilnotes` and `sample`),
141 plans in `docs/plans/`, 18 flat native bridge files in `native/bridge/`, and a 452-line root
`build.gradle.kts` registering native download and build tasks. This plan reorganizes the layout
and build definitions while keeping all Gradle project paths (`:pageboard-*`, `:pencilnotes-*`,
`:sample-*`), Maven coordinates (`io.github.valerioisufi:pageboard-*`), stored data formats, and
the sync protocol unchanged.

The responsibilities are assigned following the GRASP principles: High Cohesion, Low Coupling,
Information Expert, Protected Variations, and Pure Fabrication.

## Starting point

* **`native/bridge/`** holds 18 files from 7 different subsystems (`ink`, `pdfium`, `audio`,
  `lecture`, `canvas`, `pencilkit`, `windows-ink`) in a single flat directory, forcing prefix-based
  regexes in `NativeSources`.
* **Root `build.gradle.kts`** contains ~400 lines of custom task definitions
  (`DownloadVerifiedFile`, `ExtractPdfium`) and native build/download task registrations (`PDFium`,
  `whisper.cpp`, `Opus`, `AAC`, `LiteRT-LM`, desktop JNI, iOS static libraries), while
  `build-logic/release` already showed the pattern for keeping root tasks outside `build.gradle.kts`.
* **Repository root** holds 41 `pageboard-*` directories alongside `pencilnotes/`, `sample/`,
  `build-logic/`, `consumer-checks/`, `docs/`, `gradle/`, `native/`, and `tools/`.
* **`build-logic/release` and `PublishConventionPlugin`** assume each library sits at `<module>/`
  at the repository root (`path.substringBefore('/')`, `/$module/src`, `git diff --no-renames`).
* **`docs/plans/`** holds 141 Markdown files in one flat directory; 18 plans are missing from
  `docs/plans/README.md`, and active plans sit mixed with completed historical records.

## Requirements

1. Group native bridge files under `native/bridges/<subsystem>/` with 1-to-1 ownership per module.
2. Move root native download/build task definitions and registrations into `build-logic/native`
   without adding a dependency on `build-logic/convention` (preserving build-cache isolation from
   [ci-pr-wait.md](ci-pr-wait.md)).
3. Move all `pageboard-*` modules under `libraries/` and `pencilnotes/` + `sample/` under `apps/`,
   preserving every Gradle project path, Maven coordinate, and Xcode/Android/desktop/iOS build.
4. Keep `releasePlan` working cleanly against existing release tags (`pageboard-v0.1.0`) so pure
   directory moves of untouched files do not mark libraries as changed.
5. Separate active and standing reference plans in `docs/plans/` from completed historical plans in
   `docs/plans/archive/`, and update `docs/plans/README.md` to index every plan.
6. Leave `libraries/*/src/*Main/` KDoc references to `docs/plans/<name>.md` untouched so
   documentation reorganization does not dirty published library sources.

## Design

| Responsibility | Where | GRASP |
|---|---|---|
| Native bridge sources per subsystem | `native/bridges/<subsystem>/` | High Cohesion |
| Native download/build tasks on root | `NativeToolsPlugin` and `NativeBuildTasks` in `build-logic/native` | Pure Fabrication, Low Coupling |
| Mapping module names to repository directories | `settings.gradle.kts` and `ReleaseTask.moduleDirs` | Information Expert, Protected Variations |
| Separating pure directory moves from content changes | `filterPureMoves` and `ChangedPaths` in `build-logic/release` | Information Expert |
| Active vs historical plan lifecycle | `docs/plans/` and `docs/plans/archive/` | High Cohesion |

## Phases

One commit per phase.

| Phase | Content | Status |
|---|---|---|
| 1 | Branch `feat/repo-organization` and this plan | Done |
| 2 | Group `native/bridge/` into `native/bridges/<subsystem>/` | Done |
| 3 | Move root native build tasks from `build.gradle.kts` to `build-logic/native` | Done |
| 4 | Move `pageboard-*` under `libraries/` and `pencilnotes`/`sample` under `apps/`, with path-agnostic release tooling | Done |
| 5 | Move completed plans to `docs/plans/archive/` and refresh `docs/plans/README.md` | Done |
| 6 | Deduplicate identical store listing PNGs in `apps/pencilnotes/androidApp/fastlane/` with symlinks | Done |
| 7 | Fold micro-modules `pageboard-lecture-testing` into `pageboard-lecture` and `pageboard-session` into `pageboard-explorer` | Done |
| 8 | Verify full local iOS link (`consumer-checks/check.sh` and `xcodebuild`) and open the pull request | Done: `./consumer-checks/check.sh` (`:library-ios:linkDebugFrameworkIosSimulatorArm64`) and `xcodebuild` (`apps/sample/iosApp` with `PDFium.framework` embedded) passed |

## Decisions

* **Keep Gradle project paths and Maven artifacts flat** (`:pageboard-*`, `:pencilnotes-*`,
  `:sample-*`) via `projectDir` in `settings.gradle.kts`, so consumers, internal dependencies, and
  publishing coordinates do not change.
* **Ignore `R100` pure moves in `ReleasePlan`** when comparing against prior tags (`pageboard-v0.1.0`),
  using `git diff --name-status -M` so moving modules into `libraries/` and bridges into
  `native/bridges/` does not trigger unnecessary Maven Central publications.
* **Keep `build-logic/native` isolated from `build-logic/convention`** so edits to convention plugins
  continue to avoid invalidating Kotlin/Android compilation caches.
* **Leave KDoc `docs/plans/` comments inside `libraries/*/src/*Main/` unchanged** and document the
  archive convention in `docs/plans/README.md`.
* **Keep Roborazzi reference PNGs (`libraries/*/screenshots/*.png`) untouched** while deduplicating
  identical fastlane PNGs with symlinks: re-encoding all 203 Roborazzi PNGs with Pillow lossless
  compression saved only 0.20 MB (2.4% of 8.44 MB), which does not justify rewriting 203 binary
  files in Git history when `recordRoborazziJvm` regenerates them directly.
* **Fold `pageboard-lecture-testing` and `pageboard-session` keeping package names unchanged**
  (`io.github.valerioisufi.pageboard.lecture.testing` inside `pageboard-lecture` and
  `io.github.valerioisufi.pageboard.session` inside `pageboard-explorer`), so caller imports stay
  identical and `pageboard-ui` stays free of any dependency on `pageboard-store`.

## Left for later

None.
