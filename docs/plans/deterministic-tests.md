# Tests that do not depend on the speed of the runner

In the last days of November 2026 every run of the release pull request (`feat/release-0.1.0-rc.1`)
failed on a different test, each one green here and in most runs. This plan makes those tests,
and the ones written the same way, pass or fail for the code alone, never for the speed of the
machine or for what runs beside them.

## Starting point

The failures, from the results kept by the runs (`test-results-*`, `docs/plans/archive/ci-fixes.md`):

| Test | Runner | What failed | Why |
|---|---|---|---|
| `LayerGesturesTest.repeatedLongPressCyclesDownStackAndWraps` (`pageboard-canvas`) | `native.yml`, darwin-aarch64 | the second long press selected the element of the first one | the long press is timed by `withTimeoutOrNull` in the pointer input of `CanvasGestureHandler`, on the real clock of `ImageComposeScene` (its default context); the test sleeps 650 ms on its thread and the timer fires on another one. On a busy runner the release can arrive before the timer: a tap, not a long press. `ShapeGesturesTest.aLineHeldStillWithoutEventsBecomesAStraightLine` waits for the hold timer (`ShapeSnapper.HOLD_MS`) the same way |
| `LectureRecorderTest.recordsAnalyzesAndReviewsALecture` (`pageboard-lecture`) | `native.yml`, linux-x86_64 | `lecture.json` said `FINALIZING` | the recorder sets `status = FINISHED`, then saves (`LectureRecorder.stop`); the test waits for the status and reads the file in between |
| `IrohSyncControllerTest.membersReachEachOtherWithoutTheOwner` (`pageboard-sync-iroh`) | `native.yml`, darwin-aarch64 | `UncompletedCoroutinesError` after 1 min | it takes 0.2 s otherwise: it **hung**, not slow. `irohSyncTest` puts a 60 s `withTimeout` inside `runTest`, whose own timeout is 60 s too: `runTest` fires first and says nothing of which wait was stuck |
| `LanSyncTest.aDeviceStartedAgainIsConnectedAgainWithoutBeingFoundAgain` (`pageboard-sync-lan`) | `check.yml`, Linux and macOS | its 30 s timeout | a few seconds otherwise: hung too. The line is the shared `awaitSame`, so nobody knows which of the two waits |
| `IrohRelayTest.membersReachEachOtherThroughTheRelayWithoutTheOwner` (`pageboard-sync-iroh`) | `check.yml`, Linux (PR 11 at e8f0fcbc) | `UncompletedCoroutinesError` | the same scenario as `IrohSyncControllerTest` (the shared `membersReachEachOtherWithoutTheOwner`), through the relay: the hang is in what the scenario waits for, not in the direct paths of iroh |
| `LectureSharingTest.aLectureRecordedOnATabletIsFollowedLiveOnAComputer` (`pageboard-lecture`) | `native.yml`, linux-x86_64 (e8f0fcbc) | `TimeoutCancellationException` | its `await` is one unnamed `withTimeout(20_000)` for every step: 74 s of audio encoded and transcribed while the test waits, on a runner that builds beside it. Which of its eight waits ran out is not said |
| `LectureSharingTest.theAudioIsSharedAsTheDevicesChoose` (`pageboard-lecture`) | `native.yml`, windows-x86_64 (e8f0fcbc) | `FileNotFoundException` | already failing on Windows before this work (`docs/plans/release-readiness.md`, phases 2 and 7): a path or a file held open on Windows rather than timing. Looked at in phase 3 with the named waits; if it is not timing, left for later |
| Fixed before, as examples | | | `ContentSearchLifecycleTest` waits with `waitUntil` for the subscriptions instead of reading them after `waitForIdle`; `TranscriptionQueueTest` waits until an import is in the queue; `AdaptiveScreenshotTest.libraryTrash` a longer timeout |

The two network tests passed 12 times out of 12 here, all the cores of the Mac kept busy by
`yes` beside them (2026-11-29). Every native call on their path has a bound (`OPEN_TIMEOUT` of the
bridge, `connectTimeoutMs`, the keep-alive of `SyncEngine`): a state that stays wrong, not a thread
blocked. Without a message there is nothing to find it with.

A sweep of the 397 test files (`Thread.sleep`, `delay(n)`, `waitForIdle`, real clocks, `runTest`
around real threads) finds, besides polling loops with a bound (`while (!x) delay(20)` under
`withTimeout`, harmless):

* **A fixed wait before checking that something happened**, which fails on a slow machine:
  `WritingSuggestionsTest.warmUp` (`Thread.sleep(300)` for the words of the document to be
  built), `TileScreenTest` (five frames 100 ms apart without a new tile = "done"),
  `CatalogQueriesTest.settle` (300 ms without a statement = "settled").
* **A fixed wait before checking that something did not happen** (`TranscriptionQueueTest`,
  `LectureRecorderTest`, `LectureRecordWriteTest`, `LanTransportJvmTest`, `RecordingPlayerTest`):
  these cannot fail because the runner is slow, they can only miss a bug on it. They stay.
* **`runTest` around real I/O** (`lanTest`, `irohSyncTest`, `IrohTransportTest`): virtual time
  buys nothing there (the work runs on `Dispatchers.Default` and in the bridge), and its timeout
  competes with the test's.
* Not timing, and not in this plan: the darwin-x86_64 jobs of `native.yml` fail the native engines
  of ink and LaTeX under Rosetta 2 at every run (`InkStrokeEngineTest`, `ShapeStrokeTest`,
  `LatexEngineTest`).

## Requirements

* A unit test passes or fails for the code alone: no real clock decides it.
* An integration test (sockets, iroh, the native engines) waits for events or states, never for a
  fixed time, with bounds generous enough for a busy runner (tens of seconds).
* A wait that times out says what it waited for and the state it saw, in the message of the
  failure: the next failure on a runner is enough to find the cause.
* No retry of failed tests (no `test-retry` plugin, no `@RepeatedTest` until green): it hides the
  bugs these tests are there to find.
* No change to the libraries' public API, to the sync protocol or to a stored format. A real bug
  found in the code is fixed in the code, with its own test, in its own commit.

## Design

* **Virtual time where the code takes a clock** (Protected Variations against the speed of the
  machine): the scenes of `LayerGesturesTest` and `ShapeGesturesTest` run their coroutines on an
  `UnconfinedTestDispatcher` of a `TestCoroutineScheduler` (`ImageComposeScene(..., coroutineContext)`);
  the long press and the hold are advanced by `advanceTimeBy`, on the thread of the test. Checked:
  with 700 ms advanced the test passes, with 100 ms it fails (the clock is what decides it).
* **Wait for the event, not for a time** (Information Expert: the code knows when it is done):
  * `LectureRecorderTest` waits for `onFinished` of the recorder (called after the save), or for
    the saved record itself, before reading `lecture.json`; the same in the other tests of the
    file that read it after `FINISHED`.
  * `WritingSuggestionsTest.warmUp` waits until the words of the document are there
    (`waitUntil` on what the suggestions read), `TileScreenTest` until the tiles it checks are
    rasterized, `CatalogQueriesTest.settle` until the flows it counts have emitted the state
    expected (or keeps its heuristic with a longer quiet time, if the flows give no event).
  * `LectureSharingTest`: its `await` named at each call (`await("the review reaches the tablet")`),
    the state in the message on a timeout (the status, the transcript, the versions of the
    attachments of both devices), and a bound of 60 s for the steps that wait for the audio to be
    encoded and transcribed.
* **The network tests as integration tests** (Pure Fabrication: a small harness of their own):
  * `lanTest`, `irohSyncTest` and `irohTest` on one harness per module (`realTimeTest`): the test
    under a bound of its own, `runTest` given a larger one (3 min), so that it never fires first.
  * Every wait is named: `await("Bob has the document of Ada") { ... }`, with a timeout of its own
    (20 s) and the state in the message on a timeout: the peers of each engine, the connections of
    `LanSync`/`IrohSync` (`devices`, `measures`), the snapshots compared.
  * The whole test under a larger bound (90 s), so that a named wait always fails first.
* **Then the cause of the hangs** (phase 5): the named waits on the runners, with a temporary job
  that runs the two network test classes many times on Linux and macOS while cargo builds beside
  them, until one fails with its message. The cause is fixed where it is (a test that waits for
  the wrong thing, or a reconnection of `LanSync`/`IrohSync` that stays wrong, fixed with a test
  of its own), and the job removed.

## Phases

| Phase | Content | Status |
|---|---|---|
| 1 | This plan | Done, approved 2026-11-29 |
| 2 | Gestures on virtual time: `LayerGesturesTest`, `ShapeGesturesTest` | Done: with the clock advanced less than the timers (100 ms) both tests fail, with the time of the gesture they pass; no `Thread.sleep` left in them |
| 3 | Waits on events: `LectureRecorderTest`, `LectureSharingTest`, `WritingSuggestionsTest`, `TileScreenTest`, `CatalogQueriesTest` | Done: `LectureRecorderTest` waits for `onFinished` (after the save); the waits of `LectureSharingTest` named, 60 s, the state of both devices in the message (checked with a bound of 1 ms); its wait for `sharing.json` read the file before it was there (a `FileNotFoundException` that ends the wait at once: the failure of Windows, likely, where the file is replaced in two steps); `WritingSuggestionsTest` waits until the suggester completes "Dij"; `TileScreenTest` waits until the tiles on screen are ready, then for the rasterizations to stop, 30 s each (green three times in a row); `CatalogQueriesTest` waits for the first list of each collector and for the queries of the change before its quiet time |
| 4 | The network tests: named waits with the state, one outer bound (`LanSyncTest`, `IrohSyncControllerTest`, `IrohRelayTest`, `IrohSyncTest`, `IrohTransportTest`) | Done: `realTimeTest` and `awaitThat` in the tests of `pageboard-sync-lan` and `-sync-iroh` (a copy each: no module of tests between them); a wait names the device, what it waits for, what each device is connected to, the addresses it knows, the connections it opened (iroh) or the devices it knows and their failures (LAN). Checked with a bound of 1 ms: `Timed out after 1 ms waiting for bob to have the document as ada has it; bob (…): connected [], …, opened [d1d32398: open 3, authorized null, closed null]; ada …`. `theCheckSaysWhetherThisDeviceAnswersWhereItIsAnnounced` waited 500 ms for its discovery: it waits for the check to see the old address |
| 5 | The hangs found on the runners (temporary repeat job), their cause fixed, the job removed | Done for the hangs of `IrohSync` and `LanSync` (the job removed; the three devices of the low-level harness left for later, below). Found by the named waits on the first run of the pull request ([darwin-aarch64](https://github.com/valerioisufi/pageboard-kmp/actions/runs/46298933612)): `membersReachEachOtherThroughTheRelayWithoutTheOwner`, Bob and Cy connected to each other, authorized, and Bob's change not at Cy after 20 s. **A bug of `SyncEngine`**: a member that connects to another member before the owner's snapshot has come opens the link without the document (`acquire` gives `null`, its `Hello` says `hasDocument = false`, so the other side skips `catchUp`); when the document comes on another link, `adopt` attaches only that one. The link stays counted in `peers` (the controllers do not connect again) and carries no operation either way, for ever. On a fast machine the snapshot comes before the address of the other member. Fixed in `onSnapshot`: the links with members without the document are closed once it comes, and the controllers make them again with it; no change to what travels. Its test: `SyncEngineTest.aConnectionMadeBeforeTheDocumentCameIsMadeAgainWithIt` (virtual time; it fails without the fix, at the link still counted). Also on that run: `IrohSyncTest.devicesConnectedDirectlyKeepTheDocumentsTheSame` (linux-aarch64), Bob connected to nobody, Ada to Cy only: that harness connects once and never again; its message now says the join state and whether each link it opened ended. On the next run of the repeat job (52da5c81, 25 runs on each runner) the tests of `IrohSync` passed every time; `devicesConnectedDirectlyKeepTheDocumentsTheSame` failed once on Linux and `devicesMeetingThroughTheRelayKeepTheDocumentsTheSame` once on macOS, the same way: Cy admitted, then her only link to Ada ended, and that harness never connects again. A suspect, not shown: `onMembershipChanged` decides who to disconnect from the membership it is given, where `admit` reads the latest one ("another device may be admitted at the same time"), so an admission handled late could close a device admitted meanwhile. A test of two joins at once on the threads of the platform (40 rounds, three times) never failed without a change, so the engine is not changed on a guess; the message of that wait now says what Ada has too. On the next run (7ce14512) it failed 7 times in 50, and Ada's view settled it: the device that loses its link was just admitted, and Ada does not count it as connected either, so Ada closed it. **A second bug of `SyncEngine`**: when two devices are admitted at once, the call to `onMembershipChanged` of one of them could run after the other one was authorized, with the membership from before it, and close its link. Fixed by deciding who to disconnect from the latest membership of the access, as `admit` already does (29edcf96, no change to what travels). No test of its own: on the in-memory network the race never showed (120 rounds of two joins on the threads of the platform, without the fix); the repeat job on 29edcf96 is its evidence, 1 failure in 50 instead of 7. Also found by that job: `LanTransport.start` read the port of its listener after giving it, and a listener closed by the system in between threw `ClosedChannelException` out of `LanSync.refresh`, which ended its retries for good (`aListenerClosedBySystemListensAgain`, once on Linux): the port is read before, and a listener found closed is listened again; `aFrameLargerThanAllowedEndsTheStreamUnread` waited 5 s for its first frame under load, now 20 s; `LectureRecorderTest` waited 20 s for the transcript of a minute under Rosetta 2, now 60 s; `TranscriptionQueueTest.twoImportsAreTranscribedOneAfterTheOther` read `isBusy` after waiting for the end of the lecture, when the import is let go a moment later (darwin-x86_64, 71908338): it waits for the assistant to be idle; `LastPlaceTest` failed with `UncaughtExceptionsBeforeTest` (`check.yml`, 64752f02): the `EditorSessions` of its processes closed on `Dispatchers.Default` (their default scope), so a close could outlive its test and cancel a job of the test's `Dispatchers.Main` after `resetMain`, failing the next test. Its sessions, and the ones of `TextWrittenSurvivesTest`, close on the scheduler of the test. The job removed |
| 6 | `./gradlew jvmTest` green here three times in a row; the runs of the pull request green, linked here | Done: `jvmTest` green here three times in a row (2026-11-29, 353 result files each time), the sync modules on the iOS simulator; on the pull request at 7ce14512 [Check](https://github.com/valerioisufi/pageboard-kmp/actions/runs/46307922261), [Screenshots](https://github.com/valerioisufi/pageboard-kmp/actions/runs/46307922267) and the other jobs of [Native libraries](https://github.com/valerioisufi/pageboard-kmp/actions/runs/46307922275) green, but darwin-x86_64 (Rosetta 2: clang crashed linking the relay of the tests, the native engines failing at every run on `main` too) |

## Decisions

* The waits for "nothing happened" stay fixed delays: they cannot make a test fail on a slow
  runner, and an event for something that does not happen does not exist. Revertible.
* `runTest` kept for the tests on real networks, its bound above the test's: `runBlocking` would
  do the same, but `runTest` is plain common code on every target. Revertible.
* Named waits with a 20 s bound, the whole test 90 s: tens of times what they take here, and a
  named wait fails before the test. Revertible.
* The temporary repeat job of phase 5 lives on this branch only and goes away before the merge.
  Revertible.

## Left for later

* The native engines of ink and LaTeX under Rosetta 2 (darwin-x86_64 of `native.yml`), failing at
  every run: not a timing problem, a plan of its own.
* The three devices of `threeDevicesKeepTheDocumentTheSame` (`IrohSyncTest`, `IrohRelayTest`):
  once in 50 runs under load after the second fix (7 in 50 before), a device just admitted loses
  its only link to the owner, Ada closing it, and that harness connects once only (the controllers
  connect again). Another path closes it; the message of the wait says what each of the three has.
* `LectureSharingTest.theAudioIsSharedAsTheDevicesChoose` on Windows, if phase 3 shows it is not
  timing (a path, or a file still open when it is read or moved).
* A rule for new tests in `docs/reference.md` (virtual time or an event, never a fixed wait for
  something to happen), once this plan is done.
