package io.github.valerioisufi.pageboard.sync.iroh

import io.github.valerioisufi.pageboard.sync.SyncEngine
import kotlin.test.fail
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** How long a named wait of the tests on real networks lasts at most ([awaitThat]). */
internal const val WAIT_MS = 20_000L

/**
 * How long a test on real networks lasts at most: more than any of its waits, so that a wait
 * stuck fails first and says what it waited for.
 */
internal const val TEST_MS = 90_000L

/**
 * Runs [block] in real time, with a scope for the work of the devices: the bridge and its threads
 * do not follow a virtual clock. The bound of `runTest` is above [TEST_MS], never the one that fires.
 */
internal fun realTimeTest(block: suspend (CoroutineScope) -> Unit) = runTest(timeout = 3.minutes) {
    withContext(Dispatchers.Default) {
        val work = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            withTimeout(TEST_MS) { block(work) }
        } finally {
            work.cancel()
        }
    }
}

/**
 * Waits until [condition] holds, [what] it is: after [WAIT_MS] the test fails saying it, with
 * [state] (what the devices had then).
 */
internal suspend fun awaitThat(what: String, state: suspend () -> String = { "" }, condition: suspend () -> Boolean) {
    val met = withTimeoutOrNull(WAIT_MS) {
        while (!condition()) delay(20)
        true
    }
    if (met == null) fail("Timed out after $WAIT_MS ms waiting for $what; ${state()}")
}

/**
 * The documents and devices [engine] works with now, its joinings and the devices asking it to join,
 * the devices whose addresses it knows (see [short]).
 */
internal fun describe(name: String, engine: SyncEngine): String {
    val peers = engine.peers.value.map { "${short(it.documentId)}/${short(it.device)}" }
    val joining = engine.joining.value.entries.map { (document, status) -> "${short(document)} $status" }
    val asking = engine.joinRequests.value.map { short(it.device) }
    return "$name (${short(engine.device)}): connected $peers, joining $joining, asked to join by $asking, addresses of ${engine.addresses.value.keys.map(::short)}"
}

/** An identity or an identifier shortened for a message: its end (identities begin alike). */
internal fun short(id: String): String = id.takeLast(8)
