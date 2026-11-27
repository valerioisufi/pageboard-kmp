# Changelog

The changes of the Pageboard libraries (`io.github.valerioisufi:pageboard-*`), released together under
one version. A 0.x version may break the public API in a minor version: every break is written
here. PencilNotes has its own release notes in the stores.

## Unreleased

* `pageboard-bom`: the versions of every library, aligned.
* Protocol 6 of the synchronization (`docs/plans/protocol-6.md`): devices on version 5 cannot sync
  with it. `RestyleStrokes`, `ChangeAuthor` on `Operation` (and `DocumentSession.submit(…, author)`),
  `DocumentAttachments.takesFrom`, `owns`, `plus` and `CombinedAttachments`,
  `RefusedChanges.Reason.CLOCK_AHEAD_THERE`. The Room schema goes to version 29 (migrated).
* `LibrarySearchMatch` is a regular class (no `copy` nor `componentN`), with `highlights`;
  `highlightsOf` in `pageboard-search`.
* `InvitationLinks` is a class made by the application, given to `CollaborationDialogs`.
* `StrokeElement.baseMesh` and `baseBrush` change when a stroke is restyled.

## 0.1.0

The first release on Maven Central.

* The sync (`pageboard-sync*`) is experimental: an application that starts it opts in to
  `@ExperimentalSyncApi` (`SyncEngine`, `LanSync`, `IrohSync`, `IrohInternet`, `Collaboration`).
