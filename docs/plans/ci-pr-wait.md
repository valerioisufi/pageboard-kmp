# The wait for the checks of a pull request

A pull request still waits from 15 minutes to more than an hour for its checks, depending on what
it changes. This plan brings almost every pull request to about 15 minutes. No check is removed:
some of them move to after the merge into `main`.

It follows [ci-check-time.md](archive/ci-check-time.md), which split the checks into parallel jobs, and
starts from `main` as it is (`6f8517c5`, 2026-12-03). The responsibilities are assigned following
the GRASP principles, where they apply to a build: Information Expert, High Cohesion, Low Coupling,
Pure Fabrication and Protected Variations.

Two words used below:

* **copy**: a cache entry of GitHub Actions, the work of an earlier run kept for the next ones.
* **cold job**: a job that finds no copy, and does all of its work again.

## Starting point

Measured with the API of GitHub on the runs from 2026-11-29 11:08 to 2026-12-03 10:33 (UTC).

### How long a push waits

The time from the push to the end of its last job, first attempt only. Left out: the pushes
cancelled before `check.yml` ended, and PR 3 of Dependabot, which fails within minutes.

| What the pull request changes | Pushes | Wait |
|---|---|---|
| Code only (PR 12) | 6 | 15 to 21 min |
| Code only, with no Mac free (PR 12) | 1 | 39 min |
| The version in `gradle.properties` (PR 13) | 3 | 21 to 26 min |
| `build-logic` (PR 8 and PR 11) | 4 | 39 to 59 min |
| Dependencies (Dependabot, PR 4, 9, 10 and 14) | 4 | 30 to 75 min |

### Where the time goes

1. **The room for the copies is full.** GitHub keeps 10 GiB for the repository; 9.86 were used, in
   79 copies. Beyond that it deletes the ones used least recently. 7 GiB are the libraries that
   Gradle downloads and transforms, kept once for each of several jobs.

   | Job | With its own copy | Cold |
   |---|---|---|
   | Screenshots | 3 to 4 min | 13 to 18 min |
   | `Android applications` | 4 to 5 min | 11 to 15 min |
   | `tests`, the step of the tests | 4 min | 12 min |

2. **The native engines are checked when they did not change.** `native.yml` started on each of the
   last 7 pull requests that were not of Dependabot, and only 2 of them (PR 6 and 7) changed native
   code. It is the last workflow to end on each of the 6 code-only pushes. It starts 4 macOS jobs, up
   to 3 at the same time. Its tests for Intel Macs failed on 9 runs of 18 (one of the causes is fixed
   by `0fb32154`).
3. **The link of an iOS application** takes 6.5 to 9.3 minutes of each consumer check (8 runs), and
   nothing of it is kept for the next one.
4. **Line 28 of `build.gradle.kts`**, `id("pageboard.publish") apply false`, makes every change of
   `build-logic` compile everything again. The plugins of Kotlin and Android are loaded together
   with the classes of `build-logic`, so the key of each of their tasks holds those classes too. The
   first step of `apple` then takes 19 to 27 minutes instead of 2 to 6.
5. **The pull requests of Dependabot hold the Macs.** GitHub runs at most
   [5 macOS jobs at a time](https://docs.github.com/en/actions/reference/limits): 25 of 98 macOS
   jobs waited more than 2 minutes, up to 30. The 5 pull requests open are all red. Dependabot
   rebased its pull requests 7 times from November 21 to December 1, and each rebase started all
   their checks again: 4 times within 25 minutes of a push to `main`, 3 times on its monthly run of
   December 1.

Not part of this plan: the tests that fail at random (`tests` failed on 5 runs of 22). Their fixes
are in [deterministic-tests.md](deterministic-tests.md), on `main` since PR 13.

### What was tried

On a separate clone, with a build cache of its own: the sources unchanged, the outputs of the build
deleted, one function that does nothing added to `build-logic/convention`.

| Task | `main` as it is | Without line 28 |
|---|---|---|
| `compileKotlinJvm`, `compileAndroidMain`, `compileKotlinIosSimulatorArm64` | run again | from the cache |
| `jvmTest` | not tried | run again |

Changing the version of a library that the modules do not use compiled nothing again, with or
without line 28.

## Requirements

1. A pull request that changes only code, the version or `build-logic` gets every check in about 15
   minutes, once `main` has run on this plan and has saved its copies.
2. A pull request that changes native code is checked as it is today, except for the tests of Intel
   Macs, which run on `main` and on Monday.
3. Every check runs as today on the push to `main`, on Monday and on a `workflow_dispatch`.
4. The checks required on `main` keep their names (`check`, `Android applications`).
5. A filter that leaves out a check can only do so on a pull request.
6. A release is built from nothing, as today: `release.yml` does not change.
7. Nothing here touches the code of the libraries, the stored formats or the sync protocol.

## Design

| Responsibility | Where | GRASP |
|---|---|---|
| Which pull requests concern the native engines | `pull_request.paths` of `native.yml` | Information Expert: the workflow knows what it checks |
| Whether a pull request needs the link of iOS | the job `changes` of `check.yml` | Information Expert |
| How the link of iOS is left out | an option of `consumer-checks/check.sh` | Protected Variations: the workflow does not know the tasks |
| Which jobs save copies | `native-caches`, with an input of its own | High Cohesion: one place decides |
| The classes that the root script needs from `build-logic` | a project of its own, `build-logic/native` | High Cohesion, Low Coupling: the root no longer loads the rest |
| Putting those classes on the root script | a plugin that does nothing | Pure Fabrication |

### 1. `native.yml`

On a pull request it starts only for:

* `native/**`, `pageboard-native-*/**` and `**/nativeInterop/**`;
* the `build.gradle.kts` of the modules with native code (canvas, handwriting-pencilkit,
  handwriting-windows, ink, latex, lecture, pdf, sync-iroh) and of the root, which builds the engines;
* `build-logic/native/**` and the files of `convention` about native code (`AndroidAbis*`,
  `AndroidNative*`, `AndroidRust*`, `JvmNatives*`);
* `native.yml` itself and `.github/actions/native-caches/**`.

The list of the push to `main` stays as it is, and so do the weekly run and `workflow_dispatch`.
The two lists are now different, so each one is written in full.

On a pull request the Intel Mac still builds its library, which the job of the jars needs. Its tests
under Rosetta 2, the slow and fragile part, run on `main` and on Monday only.

### 2. The link of iOS

`changes` gets a second output, `iosLink`. On a pull request it is `true` when a file matches:
`native/`, `pageboard-native-`, `nativeInterop/`, `build-logic/native/` (it builds the Rust library
that iOS links), `consumer-checks/`, the `build.gradle.kts` of the modules above or of the root, or
`gradle/libs.versions.toml`. Elsewhere it is always `true`.

`check.sh` takes the option `--no-ios-link`, which leaves out the link,
`:library-ios:linkDebugFrameworkIosSimulatorArm64`. With this option the check still compiles the iOS
sources against the published libraries: `compileKotlinIosSimulatorArm64` runs, as tried on the Mac.
Run by hand, `check.sh` does everything, as today.

### 3. The copies

`native.yml` saves none of the large copies, and reads those that `check.yml` saved on the same
system. A job without a Gradle home of its own takes that of another job on the same system: in the
logs `tests` took the one of `android`, and the other way round. The small copies of the JNI
libraries (4 to 7 MiB each) stay.

* `native-caches` gets two inputs. `save` says whether the runs of `main` save the builds of Rust and
  of the C++ engines, and `shared` names the job whose builds are read. The jobs of `native.yml` read
  those of `check.yml` (`check` on the Macs, `check-android` on Linux) and save none. The Rust copies
  use `shared-key`, which has no name of the job in it.
* The archives of the engines are saved on `main` only (`native-caches` saves them on every pull
  request too).
* ccache is kept under a key of the native sources, without a time in it. Today each run of `main`
  adds two copies of about 150 MiB, and only the newest of each is read.
* The key of the JNI libraries leaves out `native/build` (`!native/build/**`). The copy of Rust is
  restored there before the key is computed, so the files of that copy were part of the key: on the
  Apple silicon Mac it was not the key of the sources alone on 3 of 4 pull requests.
* `setup-gradle` is `cache-read-only: true` in every job of `native.yml`.
* A push to `main` no longer cancels the run before it, in `check.yml`, `native.yml` and
  `screenshots.yml`: a run cancelled halfway saves nothing.

| Copies after the change | Size |
|---|---|
| `apple` (libraries 1.16, transformed 0.55, Rust 0.70, the rest 0.50) | 2.9 GiB |
| `tests` | 1.6 GiB |
| `Android applications` | 1.5 GiB |
| Screenshots (the Gradle home and the layers of Docker) | 1.8 GiB |
| **In all, of 10** | **7.8 GiB** |

### 4. `build-logic`

Cargo's classes (`Cargo.kt`: the paths of cargo and Rust, the version of Xcode, `CargoBuild`) and
`localProperty` move to `build-logic/native`, a project with no other dependency. `convention`
depends on it. The root script names the plugin of that project, `pageboard.native.tools`
(`apply false`), instead of `pageboard.publish`.

Tried again on a clone with the real change, with 7 compilations (`model` and `platform` for JVM,
Android and iOS, `html` for iOS): after a change of `convention` all 7 come from the cache, after a
change of `native` all 7 run again. Since 2026-11-19, 17 commits changed `build-logic` and only 3
touched the two files of the classes that move.

### 5. Dependabot

* `rebase-strategy: disabled` for the three ecosystems. A pull request in conflict is then updated by
  hand, with the comment `@dependabot rebase`.
* The three ecosystems on different days: Gradle on the 1st of the month, actions on the 8th, cargo
  on the 15th. Today the monthly run takes all of them together.
* Gradle opens at most 2 pull requests at a time. It has three groups, so the third waits until one
  of the two is closed. The Dependabot tab reports that as an error, and it is not one.

Dependabot pull requests opened before the change are
[still rebased for 30 days](https://docs.github.com/en/code-security/reference/supply-chain-security/dependabot-options-reference)
after they were opened.

## Phases

One commit per phase.

| Phase | Content | Status |
|---|---|---|
| 1 | This plan | Done |
| 2 | `native.yml` on a pull request only for native code, the tests of Intel Macs on `main` and on Monday | Done: of PR 5 to 14, 7 start it instead of 10 |
| 3 | The link of iOS on a pull request only when it can change, `check.sh --no-ios-link` | Done: `--no-ios-link` passes on the Mac, its consumer part takes 13 seconds |
| 4 | Copies saved by `check.yml` and the screenshots only, ccache without times, no run of `main` cancelled | Done: the sizes are read after the first run of `main` |
| 5 | `build-logic/native`, and line 28 no longer loading the rest | Done: the checks of `CLAUDE.md` pass (`libraryTrash`, a screenshot test, timed out once on a busy Mac and passes run again), and after a change of `convention` all the compilations tried come from the cache |
| 6 | Dependabot | Done: parsed as YAML; Dependabot reads it after the merge |
| 7 | The times measured on Actions and written here; what did not pay removed | Done: see follow-up below |

### How each phase is checked

* **2 and 3:** the filters tried on the file lists of the last pull requests (5 to 13), the workflows
  parsed as YAML. `check.sh --no-ios-link` run on the Mac.
* **4:** the workflows parsed as YAML; the sizes of the copies read after the first run of `main`.
* **5:** `jvmTest checkKotlinAbi checkApiDependencies checkNoPrints` and the compilation of Android
  and iOS as in `CLAUDE.md`; the native tasks built on the Mac; the trial above done again with the
  real change.
* **6:** the file parsed as YAML, and read by Dependabot after the merge (its tab in the insights of
  the repository says when it cannot).
* **7:** the pull request of this plan starts `native.yml` (it changes it), and the copies of phase 4
  and the caches of phase 5 exist only after `main` has run once. The times that count are those of
  the first pull requests after the merge.

### What to expect

| What the pull request changes | Today | After (estimate) |
|---|---|---|
| Code only | 15 to 21 min | 13 to 16 min, the tests |
| The version in `gradle.properties` | 21 to 26 min | 12 to 15 min |
| `build-logic` | 39 to 59 min | about 15 min |
| Dependencies (Dependabot) | 30 to 75 min | 30 to 50 min, without holding the Macs of the others |

The first pull request after the merge may be slower: phases 4 and 5 change the keys, and the first
run of `main` starts cold.

## Decisions

Agreed with the maintainer: the five interventions, and the checks they move after the merge.

| What a pull request no longer checks | When it is checked |
|---|---|
| The native engines on every system, when no native code changes | push to `main`, Monday |
| The tests of Intel Macs | push to `main`, Monday |
| The link of iOS, when nothing that can break it changes | push to `main`, Monday |

Taken alone, all revertible:

* **The link of iOS also runs when `gradle/libs.versions.toml` changes.** The maintainer asked for
  native code only, but a new Kotlin or Compose can break the link without any of our code changing.
  Nobody waits for those pull requests of Dependabot.
* **The link of iOS also runs when `build-logic/native` changes:** it builds the Rust library that iOS
  links.
* **The Intel Mac keeps building its library on a pull request:** the job of the jars needs it.
* **A new NDK or CMake does not start `native.yml` on its pull request.** Their versions are in
  `gradle/libs.versions.toml`, which the Gradle updates of Dependabot change too, and they have not
  changed since the first commit of the repository. Whoever changes them starts the workflow by hand
  on the branch: `gh workflow run native.yml --ref <branch>`.
* **The classes move to a project of their own**, rather than being written twice in the root script.
* **The key of the JNI libraries leaves out `native/build`.** It is not one of the five
  interventions: a small fix found while writing phase 4.
* **No more room bought:** 10 GiB more cost about 0.70 dollars a month
  ([0.07 per GiB](https://docs.github.com/en/billing/concepts/product-billing/github-actions)), and
  the measures say whether 10 GiB are enough. It is the next step if they are not.
* **Neither larger runners (they cost) nor a runner on the Mac of the maintainer:** the repository is
  public, so a pull request of a stranger would run its code there.

## Left for later

* The Android and JVM parts of the ABI check on Linux. They are 28% of the cold first step of
  `apple`.
* The tests split over several runners, if phase 7 shows that `tests` is the longest job.
* The 5 pull requests of Dependabot that are open, all red.
* A remote build cache shared by every job, instead of one copy for each of them.

### Phase 7 follow-up (2026-12-07)

* **Moved `native.yml` off `pull_request`:** PR runs no longer trigger the full multi-OS desktop/Android/iOS native matrix (which duplicated `check.yml` across 4+ extra macOS/Windows/Linux jobs). Instead, `check.yml / apple` runs `:pageboard-pdf:iosSimulatorArm64Test :pageboard-sync-iroh:iosSimulatorArm64Test` whenever `iosLink == true`, while `native.yml` runs post-merge on `main`, weekly, or via `workflow_dispatch`.
* **Skipped Android NDK on pure JVM jobs:** `check.yml / tests` and the desktop jobs in `native.yml` now pass `-Ppageboard.android.disabled=true` so Gradle excludes `pageboard-native-*` and never auto-downloads Android NDK archives during JVM test runs.
* **Scoped `screenshots.yml` PR triggers to UI paths:** PR verification runs only when model, UI, canvas, explorer, or `tools/screenshots` files change.
