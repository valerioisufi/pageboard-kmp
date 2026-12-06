# The builds of a release: the BOM and the applications

The libraries are released from a tag `pageboard-v*` (`release.yml`, `open-source.md`); two pieces
were left for later there and in `android-release.md`: a BOM of the libraries, and the release of
the applications from a tag `pencilnotes-v*`. This plan prepares both: the build and the workflow,
nothing published, no account or secret made (the maintainer makes them). It starts from the code
as it is (main at 48cd16e3, 2026-11-27), and is one of three plans of the work before the first
release, with [protocol-6.md](protocol-6.md) and [api-before-release.md](api-before-release.md).

The responsibilities are assigned following the GRASP principles (Information Expert, Creator,
Controller, Low Coupling, High Cohesion, Polymorphism, Pure Fabrication, Indirection, Protected
Variations).

## Starting point

1. **Every library is published with one version** (`VERSION_NAME` in `gradle.properties`, today
   `0.1.0-SNAPSHOT`) by the convention `pageboard.publish` (vanniktech maven-publish, Dokka, signed
   with `signingInMemoryKey`). A user names each library with its version; nothing lines them up.
2. **`release.yml` runs on `pageboard-v*`**: the JNI libraries of every desktop platform on their
   runners, then the publication, in the environment `maven-central`, then Dokka on Pages. It says
   that the tags `pencilnotes-v*` never release the libraries.
3. **The version of PencilNotes is written three times**: `versionCode = 4`, `versionName = "3.0"`
   (`apps/pencilnotes/androidApp/build.gradle.kts`), `packageVersion = "3.0.0"` (desktop,
   `nativeDistributions`: Dmg, Msi, Deb), `MARKETING_VERSION=3.0`
   (`apps/pencilnotes/iosApp/Configuration/Config.xcconfig`).
4. **The Android release is signed on the machine of the maintainer** (`pageboard.android.signing`:
   `pencilnotes.signing.*` in `local.properties`, or `PENCILNOTES_SIGNING_*` in the environment;
   unsigned without them). No workflow builds the applications for a release.
5. `consumer-checks/` resolves the published libraries from `mavenLocal()`, each with its version.

## Requirements

1. **A BOM** `io.github.valerioisufi:pageboard-bom`, published with the libraries at the same
   version, naming every published module: a user names the BOM's version once.
2. `consumer-checks` resolves the libraries through the BOM (so a module left out of it is seen).
3. **One version of PencilNotes**, read by the three platforms.
4. **A workflow on `pencilnotes-v*`** that checks the tag is the version, builds the Android bundle
   and APK (signed when the secrets are there, unsigned otherwise), the desktop packages on their
   systems (Dmg on macOS, Msi on Windows, Deb on Linux) and the iOS application (unsigned, checked
   only), and attaches them to a draft release on GitHub. It publishes nothing to a store; the
   maintainer publishes the draft.
5. No secret, account or environment is made here: the workflow names the ones the maintainer will
   make, and runs without them (unsigned).

## Design

* **Information Expert.** `pageboard-bom`: a module with the `java-platform` plugin and
  `pageboard.publish`, its constraints made from the projects that apply `pageboard.publish`
  (read in `settings.gradle.kts` order, so that a new library is in the BOM without a line to
  add). Its `Module.md` says how to use it; it is in `settings.gradle.kts` (not in the Dokka
  aggregate: it has no code).
* **Protected Variations.** The version of PencilNotes in `gradle.properties`
  (`PENCILNOTES_VERSION=3.0.0`, `PENCILNOTES_VERSION_CODE=4`): Android reads both, the desktop the
  first; iOS keeps `MARKETING_VERSION` and `CURRENT_PROJECT_VERSION` in `Config.xcconfig`, which a
  task checks (`checkPencilNotesVersion`, run by the workflow): Xcode cannot read
  `gradle.properties`, and a file generated for it would be one more step before every Xcode build.
* **Controller.** `pencilnotes-release.yml`:
  * `version`: the tag must be `pencilnotes-v$PENCILNOTES_VERSION`;
  * `android` (ubuntu): `:pencilnotes-android:bundleRelease assembleRelease`, signed when
    `PENCILNOTES_SIGNING_*` come from the environment `pencilnotes-release` (the key store as a
    base64 secret written to a temporary file), the mapping file kept;
  * `desktop` (macos, windows, ubuntu): `:pencilnotes-desktop:packageDistributionForCurrentOS`
    with the JNI libraries of that platform; unsigned and not notarized (the signing of macOS and
    Windows is left for later);
  * `ios` (macos): `xcodebuild` of the scheme for a generic device with `CODE_SIGNING_ALLOWED=NO`;
  * `release`: a draft release named after the tag with the files of the jobs, its notes from
    `apps/pencilnotes/CHANGELOG.md` (new) for that version.
* The workflow is checked with `actionlint` where it runs; it cannot run here (no tag is pushed).

## Phases

| Phase | Content | Status |
|---|---|---|
| 1 | `pageboard-bom`; `consumer-checks` through the BOM; `docs/reference.md` and `README.md` (the Gradle snippet with the BOM); `./consumer-checks/check.sh` | Done: `java-platform` with `pageboard.publish` (no Dokka for a platform), a constraint for each project applying `pageboard.publish` at `GROUP:<name>:VERSION_NAME` (39 today); not in the Dokka aggregate; the four consumer checks import it and name the libraries without a version |
| 2 | The version of PencilNotes in one place; `apps/pencilnotes/CHANGELOG.md`; `pencilnotes-release.yml`; the comment of `release.yml`; `docs/plans/archive/android-release.md` and `open-source.md` pointing here | Done: `PENCILNOTES_VERSION=3.0.0` and `PENCILNOTES_VERSION_CODE=4` in `gradle.properties`, read by Android and the desktop; the xcconfig of iOS repeats them, checked by `./gradlew checkPencilNotesVersion` (the workflow runs it). The version name of Android and of iOS goes from `3.0` to `3.0.0`. The workflow checked as YAML only: no `actionlint` here, and it runs only on a tag pushed |

## Decisions

1. **The BOM is made from the projects that publish** (revertible), not a list kept by hand.
2. **The applications are released as a draft on GitHub** (revertible): the stores (Play, the App
   Store) are reached by the maintainer, by hand, from the files of the draft.
3. **The desktop packages are unsigned** in this plan (revertible): signing and notarizing need
   certificates of the maintainer.

## Left for later

* Signing and notarizing the desktop packages (Apple Developer ID, a Windows certificate).
* Uploading to Play (the API of Play Console) and to App Store Connect from the workflow.
* The repository of PencilNotes apart, at 1.0 of the libraries (`open-source.md`).
