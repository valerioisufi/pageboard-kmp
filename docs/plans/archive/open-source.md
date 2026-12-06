# Opening the repository and the first release of the libraries

The repository made public on GitHub, with the files a public project needs, PencilNotes kept in it
under a name and an icon of its own, and the libraries released on Maven Central as 0.1.0 once the
repository is public. This document starts from the code as it is (main at 8fa4cb22, 2026-11-15).

The responsibilities are assigned following the GRASP principles (Information Expert, Creator,
Controller, Low Coupling, High Cohesion, Polymorphism, Pure Fabrication, Indirection, Protected
Variations).

## Starting point

* **The repository is private**, 516 commits by one author. A search of the history for keys of
  Google, GitHub and OpenAI and for private keys (PEM, PGP) found none; no file of the history is
  larger than 3 MB. `local.properties` and the `Local.xcconfig` of the iOS apps are ignored;
  `.claude/` is not versioned.
* **On GitHub** today: `main` and four branches (`feat/ci-time`, `feat/lecture-eval`,
  `feat/local-models`, `feat/native-ci-desktop-build`), no tag.
* **The license** is MIT, with `THIRD_PARTY_LICENSES.md` in every jar and Android library. Nothing
  says what the name "PencilNotes" and its icon are.
* **The README** is a reference manual of the modules and of the features; it has no screenshot, no
  link to the applications and no Gradle snippet.
* **`docs/`** holds about ninety plans of features beside the few pages a user of the libraries
  reads.
* **CLAUDE.md** speaks of the devices of the maintainer and of where the relay runs.
* **No** `SECURITY.md`, `CONTRIBUTING.md`, `CHANGELOG.md`, issue templates or `FUNDING.yml`.
* **The release of the libraries** (`.github/workflows/release.yml`) runs on every tag `v*`; it has
  never run. `VERSION_NAME` is `0.1.0-SNAPSHOT`, one version for every library.
* **Actions** has a limit of minutes on the private repository; a public one has none.

## Requirements

1. Nothing private becomes public: no secret in the history or on the branches pushed, nothing about
   the devices or the infrastructure of the maintainer in the files.
2. Whoever arrives understands in a minute what the project is: the libraries for developers,
   PencilNotes for the users, each with its links.
3. The code is MIT; the name "PencilNotes" and its icon are not, so that nobody publishes the
   application under that name.
4. Security problems are reported privately; contributions follow the rules of the project.
5. The libraries and the application are released apart: a tag of one never releases the other.
6. The first release on Maven Central (0.1.0) is tried before it is published, and says what a 0.x
   promises.

## Design

| Responsibility | Where | GRASP |
|---|---|---|
| What the project is, for a visitor | `README.md` (short: what, screenshots, links, a Gradle snippet), the reference moved to `docs/` | High Cohesion |
| The plans of the features, apart from the documentation | `docs/plans/` (the links updated) | High Cohesion |
| The name and the icon of PencilNotes | `apps/pencilnotes/TRADEMARK.md`, a line in the README and in `LICENSE`'s neighbourhood | Information Expert |
| How to report a vulnerability | `SECURITY.md` (private reporting of GitHub) | Information Expert |
| How to contribute | `CONTRIBUTING.md` (the plan first, the commits, never lose notes, the checks), `.github/ISSUE_TEMPLATE/` | Information Expert |
| What changed between releases | `CHANGELOG.md` (libraries) | Information Expert |
| Which tag releases what | `release.yml` on `pageboard-v*` (`drawview-v*` before the rename); the application on `pencilnotes-v*` (its own workflow later) | Protected Variations |
| The modules still changing | an opt-in annotation of the sync modules (`@ExperimentalSyncApi`) | Protected Variations |

### What is published on Maven

Every library, the `-testing` modules included (a store of one's own runs the tests of
`drawview-store-testing`) and the `drawview-native-*` modules the others depend on; not the
applications, the sample and `consumer-checks`. One version for all, released together.

A 0.x is experimental: the ABI stays recorded and every break is written in `CHANGELOG.md`, but a
minor version may break.

## Plan

| Phase | Content | Status |
|---|---|---|
| 1 | Checks of the history and of the branches: gitleaks on every commit; the four branches on GitHub merged or deleted there (with the maintainer) | Done here (the branches on GitHub left to the maintainer) |
| 2 | CLAUDE.md without the devices and the infrastructure of the maintainer; `docs/plans/` with the links updated | Done |
| 3 | `README.md` rewritten (screenshots from the Roborazzi images, the reference in `docs/`); `apps/pencilnotes/TRADEMARK.md`; `SECURITY.md`, `CONTRIBUTING.md`, the issue templates, `CHANGELOG.md` | Done |
| 4 | `release.yml` on the tags `drawview-v*`; `@ExperimentalSyncApi` on the sync modules (ABI recorded on purpose); Dokka on GitHub Pages | Done |
| 5 | The repository made public and its settings: protection of `main`, Discussions, private vulnerability reporting, Dependabot, secret scanning; `dependabot.yml`, the template of the pull requests, `CODE_OF_CONDUCT.md`, the badges, the environment `maven-central` | Done |
| 6 | Maven Central: the namespace `io.github.valerioisufi` verified, the PGP key and the four secrets (the maintainer's); a release candidate uploaded without publishing, checked and dropped (the tag `pageboard-v0.1.0-rc.1`, [release-readiness.md](../release-readiness.md)); then `pageboard-v0.1.0` | To do |

Open Collective and `FUNDING.yml` come after phase 5, on their own.

### Phase 1 results

* Every commit of every branch (`git log -p --all`) searched for the keys of Google (`AIza`),
  GitHub (`ghp_`, `github_pat_`), OpenAI and Anthropic (`sk-`), Slack, AWS, Hugging Face, private
  keys (PEM, PGP) and signing passwords: none. The only matches are the code of
  `drawview.android.signing` and the placeholders of its documentation (`signing.keyPassword=...`).
  gitleaks was not run (a binary to download): the secret scanning of GitHub runs on the whole
  history when the repository becomes public (phase 5).
* No key store, `local.properties`, `Local.xcconfig`, `.env` or `google-services.json` was ever
  committed.
* No address of the relay or of a machine of the maintainer: the addresses in the code are of the
  documentation ranges (`192.0.2.1`, `relay.example.com`) and of the tests.
* Left to the maintainer: the four branches on GitHub (`feat/ci-time`, `feat/lecture-eval`,
  `feat/local-models`, `feat/native-ci-desktop-build`), merged or deleted there.

### Phase 2 results

* The plans moved to `docs/plans/` (92 of them, `git mv`, their history kept); every reference to
  them (`docs/<plan>.md` in the code, the `Module.md` files, the README, CLAUDE.md and the plans
  themselves) points there. `docs/` keeps the privacy policy, and the reference of the modules
  from phase 3.
* CLAUDE.md speaks of the people who keep notes and of the maintainer; what is of the machine of
  the maintainer (the language of the conversation, the two devices on the same version of the
  protocol, where the relay runs) is in `CLAUDE.local.md`, not versioned (`.gitignore`).
* The plans keep what they recorded (the tablet a check ran on, the kind of machine of the relay):
  no address, key or account in them (alone, revertible).

### Phase 3 results

* `README.md` is short: what the project is, two screenshots, PencilNotes with its links (Google
  Play, the privacy policy), the libraries with a Gradle snippet, the minimal application and a
  table of the modules, how to build, how to contribute, the license and the credits.
* What the README said before is `docs/reference.md`, whole, its links following it.
* The screenshots are copies of the Roborazzi images (`docs/images/`), so that a change of a test
  does not change the README: the library on the desktop and the lecture assistant (alone,
  revertible: real screenshots of the application with notes in it would show more).
* `apps/pencilnotes/TRADEMARK.md`: the name, the wordmark and the icon are not under the MIT License; a
  copy published by someone else has a name, an icon and an id of its own.
* `SECURITY.md` (the private reporting of GitHub, or the address of the application), what matters
  most (the sync as untrusted input, the files opened, the notes, the secrets);
  `CONTRIBUTING.md` (the rules of CLAUDE.md for people); the issue templates (bug, idea, and the
  link to report a vulnerability); `CHANGELOG.md`.

### Phase 4 results

* `release.yml` runs on the tags `drawview-v*` only, and fails when the tag is not
  `drawview-v<VERSION_NAME>`; it may create the release of GitHub (`contents: write`). A tag
  `pencilnotes-v*` releases nothing yet.
* `@ExperimentalSyncApi` (`drawview-sync-protocol`, a warning) marks the entry points of the sync:
  `SyncEngine`, `LanSync`, `IrohSync`, `IrohInternet`, `Collaboration`. What they take and give is
  reached through them, so the rest of the sync API is not marked (alone, revertible). The sync
  modules and PencilNotes opt in in their builds. ABI recorded on purpose (the annotation class).
* The documentation of Dokka goes to GitHub Pages from the release (`documentation`, after
  `publish`): the documentation of the version released, not of `main`. The source of the Pages of
  the repository is to be set to GitHub Actions (phase 5).
* Not run: the release itself, which needs the secrets and the public repository (phase 6).

### Phase 5 results

The repository is `valerioisufi/pageboard-kmp` (renamed with the libraries, [pageboard.md](pageboard.md)),
made public by the maintainer on 2026-11-20. Its settings, through the API of GitHub:

* The description, the website (PencilNotes on Play, the documentation after the first release)
  and the topics. No wiki and no projects; Discussions on.
* Pull requests merged by rebase only, the branches updated when behind and deleted after the
  merge.
* A ruleset on `main`: no deletion, no force push, a linear history, the checks `check` and
  `Android applications` required; the administrators may bypass it, to push on `main`. The check
  of the screenshots is not required: its workflow ignores the changes of the documentation, and a
  pull request of the documentation alone would wait for it forever (alone, revertible). Neither
  are the jobs of `native.yml`, filtered by path too.
* A ruleset on the tags `pageboard-v*` and `pencilnotes-v*`: a release once tagged is neither moved
  nor deleted.
* Dependabot alerts and security updates; secret scanning with push protection; private
  vulnerability reporting; CodeQL (default setup) on the workflows.
* Actions: the token reads only and approves no pull request; the workflows of every external
  contributor wait for an approval.
* Pages from GitHub Actions; the environments `github-pages` and `maven-central` taken by the tags
  `pageboard-v*` (`github-pages` by `main` too). `release.yml` publishes in `maven-central`, where
  the four secrets go (phase 6).
* `dependabot.yml`: Gradle, the actions and cargo, once a month, grouped. Not the image of the
  screenshots, whose update means recording the references again.
* The template of the pull requests (the checks of `CONTRIBUTING.md`), `CODE_OF_CONDUCT.md` (its
  own, short, with the address of `SECURITY.md`), the badges of the README (the check, Kotlin, the
  platforms, the license; Maven Central after the first release).

Left to the maintainer, in the interface of GitHub: the image of the social preview
(`docs/images/social-preview.png`), the repository pinned on the profile.

## Decisions

* **PencilNotes stays in this repository** (with the maintainer, 2026-11-15): it is the first user of the
  libraries, and a change of both lands in one commit. It moves to a repository of its own (with its
  history, `git filter-repo`) when the libraries reach 1.0 and change slowly, or if it needs another
  license.
* **The history is published whole**, the email of the author included (with the maintainer, 2026-11-15:
  it is already public through other repositories). Rewriting it would change every hash.
* **The tags are `drawview-vX.Y.Z` and `pencilnotes-vX.Y.Z`** (alone, revertible): `pageboard-vX.Y.Z` since the rename ([pageboard.md](pageboard.md)), `pageboard-vX.Y.Z-rc.N` for the candidates.
* **The repository becomes public before the first release on Maven**: the POM points to it.

## Left for later

* A BOM of the libraries: done, `pageboard-bom` ([release-builds.md](release-builds.md)).
* The release of the desktop and iOS applications from a tag `pencilnotes-v*`: prepared,
  `pencilnotes-release.yml` ([release-builds.md](release-builds.md)).
* The repository of PencilNotes apart, at 1.0 of the libraries.
