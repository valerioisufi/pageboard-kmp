package io.github.valerioisufi.pageboard.sync

import io.github.valerioisufi.pageboard.platform.currentTimeMillis
import io.github.valerioisufi.pageboard.sync.protocol.ExperimentalSyncApi
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * When this device visits the store of the changes kept for the devices offline (GRASP
 * Controller, see `docs/plans/store-and-forward-relay.md`, "Fetching what was missed"):
 *
 * * once started, after [firstDelayMs] (the first round of direct connections);
 * * when the application comes to the foreground or the network changes ([visitSoon]);
 * * every [foregroundPeriodMs] in the foreground, every [backgroundPeriodMs] in the background
 *   ([inBackground]), while a member of some access was not connected at the last visit;
 * * when [changes] of this device settle for [quietMs], while a member was not connected;
 * * before the application goes to the background ([beforeBackground]), to leave what waits.
 *
 * A visit failing (the store not reachable) is said in [failure], and made again at the next of
 * these; the engine goes on.
 */
@ExperimentalSyncApi
public class MailboxVisits(
    private val engine: SyncEngine,
    private val store: MailboxStore,
    private val scope: CoroutineScope,
    private val changes: Flow<Any?> = emptyFlow(),
    private val firstDelayMs: Long = 5_000,
    private val foregroundPeriodMs: Long = 5 * 60_000,
    private val backgroundPeriodMs: Long = 30 * 60_000,
    private val quietMs: Long = 2_000
) {
    private val lastState = MutableStateFlow<MailboxVisit?>(null)
    private val failureState = MutableStateFlow<String?>(null)
    private val visitedAtState = MutableStateFlow(0L)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val reschedule = Channel<Unit>(Channel.CONFLATED)
    private val lock = Mutex()
    private var background = false
    private var jobs = emptyList<Job>()

    /** What the last visit did, `null` before one. */
    public val last: StateFlow<MailboxVisit?> = lastState.asStateFlow()

    /** Why the last visit failed, `null` when it did not. */
    public val failure: StateFlow<String?> = failureState.asStateFlow()

    /** When the last visit ended well (milliseconds since the epoch), `0` for none. */
    public val visitedAt: StateFlow<Long> = visitedAtState.asStateFlow()

    /** Starts the visits. */
    @OptIn(FlowPreview::class)
    public fun start() {
        if (jobs.isNotEmpty()) return
        jobs = listOf(
            scope.launch {
                delay(firstDelayMs)
                while (true) {
                    visit()
                    // Periodic only while some member was not connected; a wake-up at any time; the
                    // wait counted again from a change of the period (the background)
                    do {
                        val period = if (background) backgroundPeriodMs else foregroundPeriodMs
                        val waitsFor = if ((lastState.value?.offline ?: 1) > 0) period else Long.MAX_VALUE / 2
                        val again = select {
                            wake.onReceive { false }
                            reschedule.onReceive { true }
                            onTimeout(waitsFor) { false }
                        }
                    } while (again)
                }
            },
            scope.launch {
                changes.drop(1).debounce(quietMs).collect {
                    if ((lastState.value?.offline ?: 1) > 0) wake.trySend(Unit)
                }
            }
        )
    }

    /** The application came to the foreground, or the network changed: a visit soon. */
    public fun visitSoon() {
        wake.trySend(Unit)
    }

    /** The application is in the background ([value]) or not: the period of the visits follows. */
    public fun inBackground(value: Boolean) {
        if (background == value) return
        background = value
        if (value) reschedule.trySend(Unit) else wake.trySend(Unit)
    }

    /** A visit now, before the application goes to the background: what waits is left. */
    public suspend fun beforeBackground(): MailboxVisit? = visit()

    /** Stops the visits (a visit under way ends first). */
    public fun stop() {
        jobs.forEach { it.cancel() }
        jobs = emptyList()
    }

    /** One visit, one at a time; `null` when it failed. */
    public suspend fun visit(): MailboxVisit? = lock.withLock {
        try {
            engine.visit(store).also {
                lastState.value = it
                failureState.value = null
                visitedAtState.value = currentTimeMillis()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failureState.value = e.message ?: e::class.simpleName
            null
        }
    }
}
