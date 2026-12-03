# Announcing on the local network only when it changes

Extracted from phase 4 of `feat/iphone-library-sync` (2026-11-24) on `main`, with no change to
the public ABI, the sync protocol, or the user interface.

The responsibilities are assigned following the GRASP principles.

## Starting point

* `DocumentSharing.edit` saves and emits `changedFlow` on every call, even when the document's
  accesses did not change (for example, `learn` or `update` returning the same state). Note that
  `SignedMembership` has no structural `equals`, so `DocumentAccess` equality must check canonical
  encoded state (`encode()?.encode()`) as well as reference identity.
* `LanSync.announce` calls `discovery.advertise` on every `start`, `sharingChanged`, `join`, and
  `refresh` without checking whether the port or TXT attributes changed.
* `BonjourLanDiscovery.advertise` (`iosMain`) and `JmdnsResponder.advertise` (`jvmMain`) always
  stop/unregister the service and publish a new one, causing mDNS name probing every few seconds on
  iOS even when only TXT attributes changed.

## Requirements

1. A no-op `DocumentSharing.edit` does not save or emit `changedFlow`.
2. `LanSync.announce()` skips `discovery.advertise` when `(port, attributes)` has not changed since
   the last announcement, unless forced (`refresh(networkChanged = true)`, renewed discovery, or a
   restarted listener).
3. When the service name and port are the same and only TXT `attributes` changed,
   `BonjourLanDiscovery` and `JmdnsResponder` update the TXT record in place without re-probing.
   When called with the same `(name, port, attributes)` (forced re-announcement), they republish
   the service so a system-stopped announcement recovers.
4. Zero changes to the public ABI (`checkKotlinAbi`) or sync protocol (`PROTOCOL_VERSION`).

## Design

| Responsibility | Class (module) | GRASP |
|---|---|---|
| Skipping no-op access edits | `DocumentSharing.edit` (`pageboard-sync`) | Information Expert |
| Tracking last announced `(port, attributes)` and forcing on network recovery | `LanSync` (`pageboard-sync-lan`) | Information Expert, Low Coupling |
| Updating TXT record in place vs republishing | `BonjourLanDiscovery` (`iosMain`), `JmdnsResponder` (`jvmMain`) | Protected Variations |

## Plan

| Phase | Content | Status |
|---|---|---|
| 1 | This plan | Done |
| 2 | `DocumentSharing.edit`, `LanSync`, `BonjourLanDiscovery`, `JmdnsResponder`, and unit tests (`LanSyncTest`, `DocumentAccessTest`). Checks of `CLAUDE.md` on sync modules (`jvmTest`, `iosSimulatorArm64Test`, `checkKotlinAbi`, `checkApiDependencies`, `checkNoPrints`, Android/iOS compile) | Done: `aNoOpChangeDoesNotEmitChanged` and `aDocumentAnnouncedOnceIsNotAnnouncedAgainUnlessChangedOrForced` fail without the fix and pass with it; `:pageboard-sync:jvmTest`, `:pageboard-sync-lan:jvmTest`, `:pageboard-sync:iosSimulatorArm64Test`, `:pageboard-sync-lan:iosSimulatorArm64Test`, `checkKotlinAbi`, `checkApiDependencies`, `checkNoPrints`, `compileAndroidMain`, and `compileKotlinIosSimulatorArm64` all pass with zero ABI changes |

## Decisions

### Taken alone (revertible)

* `LanSync.announce()` keeps its public signature (`force = false`), delegating to a private
  `announce(force: Boolean)` helper so the public ABI of `pageboard-sync-lan` stays unchanged.
* `DocumentSharing.edit` compares `access === before || before.encode()?.encode() == access.encode()?.encode()`
  because `SignedMembership` compares by bytes only when encoded.
* Updating TXT in place applies only when `attributes` changed on an already-published `(name, port)`;
  forced re-announcements with identical `(name, port, attributes)` still stop and republish.

## Left for later

* The remaining items of `feat/iphone-library-sync` (`SyncEngine.stopped` connection reasons,
  `LanDevice.joiningHere`, `NobodyFound` incoming connection filter, 7-language strings, and
  screenshots) each require ABI and UI changes in a plan of their own.
