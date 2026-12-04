# The time of the checks of a pull request

A pull request waits about an hour for `check.yml`, and again after every push. This plan makes the
checks of a pull request run side by side, on the runners that suit them, only when they can change
the result, and makes the caches of `main` survive so that a pull request reuses them. It follows
[ci-time.md](../ci-time.md), which made `native.yml` run only when it has something to check, and
starts from `main` as it is (`ef43739a`, 2026-11-29). Its runs are measured on the pull request of
[release-readiness.md](../release-readiness.md) (PR 7) and on the pushes of `main` before it.

The responsibilities are assigned following the GRASP principles, where they apply to a build:
High Cohesion, Low Coupling, Information Expert and Protected Variations.

## Starting point

### Where the time goes

`check.yml` has two jobs: `check`, on one `macos-26` runner (3 cores, 7 GB), and `Android
applications`, on Linux (3 to 4 minutes). The steps of `check`, one after the other:

| Run | Tests and public API | Every platform | The libraries as another developer uses them | In all |
|---|---|---|---|---|
| `main`, 2026-11-26 (45827556088) | 30 min | < 1 min | 33 min | 68 min |
| `fix/ci-main`, 2026-11-23 (45246820944) | 20 min | < 1 min | 35 min | 58 min |
| PR 7, 2026-11-28 (46170495546) | 48 min | < 1 min | 22 min (failed) | 74 min |

* **The tests themselves are a small part.** Summed over every suite, `jvmTest` takes about 12.5
  minutes on a Mac (most in `pageboard-explorer`, 4.1, and `pageboard-sync`, 3.2); the screenshot
  tests 2.1 of them. The rest of the step is compiling about 40 modules, their JNI libraries and the
  bridge of iroh on three cores.
* **The build cache serves little**: 34 tasks of 1008 from the cache on `main` (2026-11-26), 198 of
  1004 on `fix/ci-main`, 28 of 1064 on PR 7, whose `build-logic` changes every key.
* **The consumer checks** publish every library to `mavenLocal` (2199 tasks executed of 2945:
  every target, iOS included) and then build the consumer projects, after the tests, on the same
  runner, at every push, whatever it changes.

### The caches of GitHub

The repository has 10 GB of caches; it uses 9.9 GB in 61 entries (2026-11-29), and GitHub evicts the
least recently used beyond that. Every run of a pull request saves caches of its own, under keys
with a time in them: `ccache-check-<time>` (158 MB), `ccache-check-android-<time>` (150 MB), the Rust
target of `check` (1 GB) and of `Android applications` (0.5 GB), the Gradle home of the screenshots
(1.2 GB). Four pushes of PR 7 saved about 4 GB. The Gradle home of `main` for `check` is 205 MB.

### The checks required on main

The ruleset of `main` requires the checks `check` and `Android applications`. The screenshots
(`verify`) are not required.

### The references recorded by the workflow

`record` of `screenshots.yml` commits the references with `GITHUB_TOKEN`, whose pushes start no
workflow: the pull request stays without its required checks until somebody pushes again (on PR 7,
2026-11-28, a commit of documentation was pushed for that).

## Requirements

1. A pull request gets every required check in about 25 minutes when it does not change the
   published API or the build, instead of about an hour.
2. Every change is still checked as today on the push to `main`: tests, ABI, every platform, the
   consumer checks.
3. The checks required on `main` keep their names (`check`, `Android applications`): no change to the
   ruleset.
4. A filter that skips a check can only skip it on a pull request, never on `main`, on a
   `workflow_dispatch` or on a weekly run.
5. The references recorded by `record` start the checks of their commit.
6. A release is built from nothing, as today (`release.yml` unchanged).
7. Nothing here touches the code of the libraries, the stored formats or the protocol.

## Design

| Responsibility | Where | GRASP |
|---|---|---|
| The tests of the JVM and the checks that need no Apple target | job `tests`, on Linux | High Cohesion |
| The ABI dumps (their klib part needs the Apple targets) and the iOS compilation | job `apple`, on `macos-26` | High Cohesion |
| The libraries as another developer uses them | a last step of `apple`, when they can change | Information Expert: the job that compiled every target publishes them |
| Whether a pull request changes what another developer sees | a first job `changes` (`git diff` against the base, no third-party action) | Information Expert: the workflow knows what each check reads |
| The required name `check`: green when every job is green or skipped on purpose | a last job `check` (`needs` all, `if: always()`) | Protected Variations: the ruleset does not see how the work is split |
| Which runs save the caches | `native-caches` and `screenshots-environment`: save on `main` only, read everywhere | Protected Variations |
| Starting the checks of what `record` committed | `record`: `gh workflow run` of `check.yml` and `screenshots.yml` on the branch | Indirection |

### The jobs of check.yml

* **`changes`** (Linux, seconds): on a pull request, `git diff --name-only` between the base and the
  head; `consumers=true` when a file matches `**/api/**`, `build-logic/**`, `**/build.gradle.kts`,
  `build.gradle.kts`, `settings.gradle.kts`, `gradle/**`, `gradle.properties`, `consumer-checks/**`,
  `native/**`, `.github/workflows/check.yml`. Always `true` on a push, a `workflow_dispatch` and the
  `schedule`.
* **`tests`** (`ubuntu-24.04`, 4 cores, 16 GB): `jvmTest checkApiDependencies checkNoPrints`
  under `xvfb-run` (some tests open windows), without the classes `*ScreenshotTest`
  (`-Ppageboard.screenshots.skip=true`): `verify` of `screenshots.yml` runs them where they count, with the native caches; the JNI libraries of Linux, as
  the screenshots already build them.
* **`apple`** (`macos-26`): `checkKotlinAbi compileKotlinIosSimulatorArm64` (`checkKotlinAbi`
  compiles the JVM, Android and both iOS targets of every library already), then
  `./consumer-checks/check.sh` when `needs.changes.outputs.consumers == 'true'`. The consumer checks
  were first a job of their own: on a runner of its own the publication compiled every target again,
  for 92 minutes (phase 5).
* **`Android applications`**: unchanged.
* **`check`**: fails when `changes`, `tests` or `apple` failed or was cancelled.
* A weekly `schedule` (Monday, as `native.yml`) runs everything, so a wrong filter is found within a
  week.

The wall time becomes the longest of the jobs rather than their sum: measured in phase 5.

### The caches

* ccache (`hendrikmuhs/ccache-action`, `save`) and Rust (`Swatinem/rust-cache`, `save-if`) saved on
  `main` only; the pull requests read them.
* The Gradle home of the screenshots saved on `main` only.
* `setup-gradle` already writes on the default branch only; with the room left, the build cache of
  `main` should stay. Phase 2 measures the tasks taken from the cache on a pull request that touches
  one module, and looks for the tasks that are never taken (the JNI libraries, the links of
  Kotlin/Native) if they stay low.

### The references of record

After its commit, `record` runs `gh workflow run check.yml --ref <branch>` and
`gh workflow run screenshots.yml --ref <branch>` (a `workflow_dispatch` is the event that
`GITHUB_TOKEN` may start), with `permissions: actions: write`. The checks of a commit are matched by
name, whatever event ran them, so the required `check` and `Android applications` of the new head are
those runs. `screenshots.yml` gets a `workflow_dispatch` that verifies when no `branch` to record is
given.

## Phases

| Phase | Content | Status |
|---|---|---|
| 1 | This plan | Done |
| 2 | The caches saved on `main` only; the old entries of the pull requests left to expire; the hits of the build cache measured on a pull request of one module | Done: ccache (`save`), Rust (`save-if`), the Gradle home of the screenshots (`actions/cache/restore`, saved by `verify` on `main`) and the layers of its image (`cache-to` on `main`) saved by `main` only; `native.yml` takes the same `native-caches`. The hits measured in phase 5 |
| 3 | `check.yml` in the jobs `changes`, `tests`, `apple` and the gate `check`; the weekly run; the tests that differ on Linux, if any, fixed | Done: the jobs as designed, `apple` keeping the caches of the former `check`; the filter tried on sample paths (a directory `api/` of the sources also runs the consumer checks: more checks, never fewer). The workflow checked as YAML only (no `actionlint` here); the tests on Linux run on the pull request |
| 4 | `record` starting the checks of its commit; `screenshots.yml` verifying on `workflow_dispatch` | Done: `record` (with `actions: write`) runs `gh workflow run` of `check.yml` and `screenshots.yml` on the branch once it pushed; `workflow_dispatch` of `screenshots.yml` records with a `branch`, verifies without. Tried on the pull request of this plan |
| 5 | The times measured on Actions and written here; what did not pay removed | Done: two runs measured (below); the consumer checks back after the compilation of `apple`, `xvfb-run` for the tests on Linux, the work done twice removed. Check takes 40 minutes with the consumer checks, about 22 without them, against 58 to 74 |

## Measures

### First run, PR 8 (46215667621, 2026-11-29)

| Job | Runner | Time | Result |
|---|---|---|---|
| `changes` | Linux | 14 s | passed |
| `tests` | Linux | 15 min (13.7 for the tests) | one failure: `WindowDecorTest` opens a window, `HeadlessException` without a display |
| `apple` | macOS | 29 min (27 for ABI and compilation) | passed |
| `consumers` | macOS | 95 min (92 for the consumer checks) | passed |
| `Android applications` | Linux | 26 min (8 the applications, 16 the lint of the libraries that PR 7 added) | passed |

* The tests on Linux take 15 minutes against 20 to 48 on the macOS runner.
* Twice the same work, removed: `compileAndroidMain` in `apple`, which `checkKotlinAbi` and the lint
  of `Android applications` compile already; the screenshot tests in `tests`, about 2 of the 12.5
  minutes of the tests, run again by `verify`. Left as they are, since removing them would check
  less: the lint (16 minutes, not on the longest path), the sample application of every pull
  request, CodeQL for C# (one file of `tools/handwriting-bench`, a setting of the repository).
* Alone on a runner, the consumer checks compile every library for every target again: 92 minutes,
  against 22 to 35 after the tests on the same runner. They go back after the compilation of `apple`,
  which leaves `apple` at about 27 minutes without them and 50 to 60 with them.
* `native.yml` did not start on this run nor on PR 7 since 2026-11-28: its line 97 was not valid
  YAML (a `: ` in a plain `run`), written by PR 7 and now on `main`. Fixed here.

### Second run, PR 8 (46257190352, 2026-11-29), with the consumer checks

| Job | Runner | Time | Result |
|---|---|---|---|
| `changes` | Linux | 11 s | passed |
| `tests` | Linux | 18.5 min (17.1 for the tests) | passed |
| `apple` | macOS | 38.5 min: 19.0 ABI and compilation, 17.5 the consumer checks | passed |
| `Android applications` | Linux | 11 min (5.8 the applications, 3.6 the lint) | passed |
| `check` | Linux | 2 s | passed |

* The workflow takes 39.5 minutes from start to end, against 58 to 74 before. This pull request
  changes the build, so the consumer checks ran: the case of the longest wait. Without them `apple`
  takes about 21 minutes, and the workflow about 22.
* The consumer checks after the compilation of `apple` take 17.5 minutes, against 92 in a job of
  their own.
* `native.yml`, valid again, ran its jobs for the first time since PR 7: its tests on Linux failed
  in `buildMailboxStore`, two cargo started together by Gradle and rustup downloading the toolchain
  of `rust-toolchain.toml` twice into the same files. `buildMailboxStore` now runs after
  `buildIrohDevRelay`.

## Decisions

Taken alone, all revertible:

* **Stacked on PR 7**, its pull request based on `feat/release-readiness`: PR 7 changes
  `check.yml` (it adds `checkApiDependencies`, `checkNoPrints` and the lint of the libraries) and
  `consumer-checks/`, so this work starts from it rather than from `main`, to avoid two versions of
  the same file. GitHub moves the base to `main` once PR 7 is merged.
* **A gate job keeps the name `check`**, rather than changing the required checks of the ruleset:
  the ruleset is the maintainer's, and the split can change again without touching it.
* **The filter is a `git diff` in a step**, not a third-party action: one less dependency holding the
  token of the run.
* **The JVM tests on Linux**: more cores and memory for the same price (none, the repository is
  public), and the screenshots already build and test there. The macOS runner keeps what needs Xcode.
* **The consumer checks stay on macOS, after the compilation of `apple`**: they publish the iOS
  targets, which a Linux runner cannot build, and reuse what `apple` compiled.
* **No sharding of `jvmTest`** until phase 5 shows that `tests` is the longest job.

## Left for later

* The consumer checks in a job of their own, once the build cache of `main` serves a pull request:
  then the publication would not compile everything again.
* Larger runners: not before these savings are measured (as in [ci-time.md](../ci-time.md)).
* Phase 6 of [ci-time.md](../ci-time.md), the measures of `native.yml`, which this plan does not touch.
