# Releases of the changed modules only

Maven Central limits what is published in a month, and one complete release of Pageboard is over the
limits. This plan makes a release publish only the modules that changed, with a check that the mix
of old and new modules works. It changes how the libraries are released
([release-builds.md](archive/release-builds.md), [release-readiness.md](release-readiness.md)); it does not
touch the code of the libraries, the stored formats or the sync protocol.

The responsibilities are assigned following the GRASP principles, where they apply to a build.

## Starting point

* **The limits** (Usage Center of the Portal, 2026-12-03): 1,000 files, 80 MB and 7 releases in a
  calendar month. Signatures and checksums count as files. The grace period ends on 2027-01-02;
  after it, a release over a limit is refused.
* **0.1.0**: 40 modules, 169 artifacts, 3,928 files, 163 MB.
* **One version for all**: `VERSION_NAME` is the version of every module and of `pageboard-bom`.
  Every module depends on the BOM, so Gradle takes all of them at the version of the highest BOM.

What a module costs, with its files for every platform:

| Modules | Files | MB |
|---|---|---|
| A module for every platform (31 of them) | 112 to 128 | 0.1 to 23 |
| The heavy ones: `-pdf`, `-ui`, `-sync-iroh`, `-lecture` | 496 together | 77 together |
| `-handwriting-pencilkit` | 100 | 0.2 |
| `-handwriting-mlkit`, `-handwriting-windows` | 44 each | 0.2 together |
| The five `pageboard-native-*` | 20 each | 23 together |
| `pageboard-bom` | 8 | less than 0.1 |

So a month has room for **about 8 modules**, and fewer when the heavy ones are among them.

How many modules use a module, directly or through another, not counting tests:

| Module | Used by |
|---|---|
| `-platform` | 33 |
| `-model` | 29 |
| `-store` | 15 |
| `-ink` | 13 |
| `-canvas` | 12 |
| `-html`, `-handwriting` | 9 |
| `-ui` | 8 |
| `-ml` | 6 |
| every other | 4 or fewer |

A fix inside a module is therefore cheap wherever it is. A **break** of the public API of a base module
(`-platform`, `-model`, `-store`, `-ink`, `-canvas`) may be over the limit of a month, when many modules use what breaks.

## Requirements

1. A release publishes the modules that changed and the BOM, nothing else.
2. An application that uses the BOM gets a set of versions that were built and tested together.
3. A release that would mix incompatible modules fails before the upload.
4. A release over 1,000 files or 80 MB fails before the upload, unless the maintainer says otherwise.
5. During development nothing changes: one `-SNAPSHOT` version for every module, and the
   applications use the modules of the checkout.
6. A complete release stays possible, for when the limits are raised.

## Design

| Responsibility | Where | GRASP |
|---|---|---|
| The version each module was last published at | `gradle/module-versions.properties` | Information Expert |
| The version a build gives to a module | `ModuleVersions` in `build-logic/release` | Information Expert |
| Which modules changed, and why | task `releasePlan` (`pageboard.release` in `build-logic/release`) | High Cohesion, Pure Fabrication |
| Whether the chosen modules fit together and fit the limits | task `checkRelease` | Protected Variations |
| Uploading only the chosen modules | task `publishRelease`, run by `release.yml` | Controller |
| The versions an application gets | `pageboard-bom` | Indirection |

### The versions

* `VERSION_NAME` becomes the number of the **release**, and the version of the BOM.
* A module takes the number of the release that publishes it, and keeps it until it is published
  again. There are no separate counters. After a 0.1.1 that fixes only the sync:
  `pageboard-bom` 0.1.1, `pageboard-sync` 0.1.1, every other module 0.1.0.
* `gradle/module-versions.properties` has one line for each module (`pageboard-sync=0.1.1`). It starts
  with every module at 0.1.0. The modules a release publishes are those whose line is `VERSION_NAME`.
* With a `-SNAPSHOT` version the file is ignored, and every module has the version of the snapshot.
* A number is never used again: each release is 0.1.1, 0.1.2 and so on, or 0.2.0 when an API breaks.

### Which modules changed

`./gradlew releasePlan` compares each module with the tag of its version and prints the modules to
publish, the reason of each one, and the files and MB they take. A module is in the list when:

1. its own sources changed (`src/*Main`, `build.gradle.kts`, `gradle.properties`, `consumer-rules.pro`,
   or its part of `native/`); tests, `Module.md` and comments on their own page do not count;
2. it is one half of a native pair and the other half is in the list, when the native sources
   changed (`pageboard-ink` and `pageboard-native-ink`, and so on);
3. a module it uses **breaks** its public API: a line of its `api/` dump is gone, or there is a new
   abstract member of a type already there, entry of an enum or subtype of a sealed type (a `when` built before
   does not know it). The modules that use what breaks are added (see below). Any other
   new line adds nothing. The dumps do not show the value of a constant nor the body of an inline
   function: a change of one is for the maintainer to see.

A change to what every module shares (`build-logic`, `gradle/libs.versions.toml`) is shown and does not
put 40 modules in the list: the modules already published keep working as they were built. The
maintainer adds by hand those that need it, for example after a security fix of a dependency.

### Who uses what breaks

`ApiUses` (Information Expert) reads what each module that depends on the broken one uses:

* the compiled code it published, its jar and its Android library, from Maven Central: the members it
  calls, the types it names or extends, each `when` that knows all the cases;
* the sources it compiles for iOS alone, as text: a name that is there counts as used. What the
  other source sets compile for iOS is the code of the JVM.

What cannot be known (no compiled code, a line of a dump not understood) counts as used: a module is
published too many times rather than too few.

### What can wait

The maintainer may leave a changed module out, to fit in the month, **only if no module of the
release uses it**. Otherwise a published module would be built on code nobody can download.
`checkRelease` enforces this. It also fails when:

* a module has no line in the file, or a line names a version that is neither this one nor on Maven Central;
* a module has a line with the version of the release and its version is already on Maven Central;
* a removed line of an API is not followed by the modules that use it;
* the dumps of the API are not those of the sources (`checkKotlinAbi` of the modules published);
* the files of the release are more than 1,000 or 80 MB
  (`-Ppageboard.release.overLimits=true` to publish anyway).

`checkRelease` counts the real files, published to a directory of the build. It knows this release
only: the maintainer reads in the Usage Center what the month already used.

### The proof that the mix works

`consumer-checks` gets a second way to run, `check.sh --release`: the modules of the release come from
a local repository that holds **only them**, all the others **from Maven Central**. It is what a user
will download. The consumer projects run on it (desktop, Android, iOS), and the tests do not change.
A new project, `mix-jvm`, takes every library of the desktop and checks that each class, method and
field one uses is in the one that has it, since the other projects use only some of the libraries. iOS
and Android have no such check: most of their sources are the same, and the dumps of the API cover
them.

`release.yml` runs it before the upload, on the machine that publishes.

The public API does not say everything: a module can change what it does and keep its API. Two
things cover it: the consumer checks on the mix, and the review of the list by the maintainer.

### The release

1. `./gradlew releasePlan`, on `main` with its checks green.
2. A pull request sets `VERSION_NAME`, the lines of the modules and the section of `CHANGELOG.md`,
   which names the modules published.
3. The tag `pageboard-vX.Y.Z`: `release.yml` builds the natives, runs `checkRelease` and the checks on the mix,
   uploads, then makes the release of GitHub and the documentation as now.

The natives of the five desktop platforms are built only when a module of the release carries them.
The PDFium of iOS is attached to every release, so "the release of the version of the BOM" stays true.
A candidate `-rc.N` stays possible. It is no more required before a small release: whether a dropped
deployment counts in the limits is not written by Sonatype.

## Phases

| Phase | What | Status |
|---|---|---|
| 1 | The versions: the file, `ModuleVersions`, the POM and the Gradle metadata of a module naming the right versions of the others, the BOM | Done: the POMs and the metadata of a 0.1.1 with `pageboard-sync` alone looked at |
| 2 | `releasePlan`: the changed modules, the reasons, the native pairs, the API breaks; its tests | Done: tried on changes made and undone (a fix, a break, a test, a native source) |
| 3 | `checkRelease` and `publishRelease`; `check.sh --release` with Maven Central | Done: `checkRelease` fails on a module built on one that waits, on a dump not updated and on a break whose users are not published |
| 4 | `release.yml`, `docs/reference.md`, `CLAUDE.md`, `CHANGELOG.md` (it says "released together under one version"), the versions set to 0.1.1-SNAPSHOT | Done: `release.yml` runs only on a tag, so its first run is the first partial release |
| 5 | A trial without upload on a real change: one module with a fix, its POMs and the consumer checks looked at | Done (2026-12-03): a 0.1.1 with `pageboard-sync-lan` alone has 120 files and 0.6 MB; the consumer projects build and run on it with the rest of 0.1.0 from Maven Central, on the desktop, Android and iOS; a break published without its users is found by `mix-jvm` too |
| 6 | A break reaches only the modules that use what breaks | Done: a field added to `TextElement` and to `Stamp` breaks 9 published modules (`mix-jvm`); the plan names these 9 and 2 more, for the sources of iOS, where it named 29 |

Nothing is uploaded by these phases. The first partial release is tagged when the maintainer says so.

## Decisions

Each one is revertible until the first partial release.

* **The number of the release is the version of the module**, instead of a counter for each module: a
  version says at once which release, tag and changelog it belongs to.
* **The BOM is published every time**: it is what keeps the modules aligned, and takes 8 files.
* **The list is written by hand from `releasePlan`**, and checked: what goes on Maven Central cannot be
  taken back, so a person confirms it.
* **A break of an API reaches the modules that use what broke** (asked by the maintainer on 2026-12-03; it
  was every module that depends on the broken one). In doubt a module counts as using it.
* **Shared build changes do not publish every module.**

## Left for later

* Fewer breaks: a class that takes a new field may keep its old constructor and `copy`. It is not a
  rule: a release of all the modules would not need it. It is for the case of a field that makes a
  release too big.
  * The field is the last one and has a default value. Tried on `Stamp` and undone, on 2026-12-03.
  * With the old forms written by hand and hidden, the libraries of 0.1.0 work on the desktop and an iOS
    application links.
  * With `@IntroducedAt` of Kotlin (experimental) the dumps of the API lose nothing; it was not run
    with the libraries of 0.1.0.
  * Before using either one, `apiBreaks` has to learn that a declaration that only becomes `synthetic`
    in a dump of the JVM is not gone.
* The request to Sonatype for higher limits: still worth sending, since a break of a base module
  does not fit in a month.
* Splitting a complete release over more months: refused, the modules would miss their dependencies
  in between.
* Making the modules smaller: `-ui` is 20 MB (its resources are in each of its platforms), `-pdf` 22 MB (its
  native libraries). The jar of `-pdf` carries the PDFium of Windows on ARM, for which no bridge is built.
* `pageboard-lecture-testing` not published any more.
* The unstable test of `pageboard-sync-lan` (`aDeviceStartedAgainIsConnectedAgainWithoutBeingFoundAgain`), red
  on `main` on 2026-12-03.
