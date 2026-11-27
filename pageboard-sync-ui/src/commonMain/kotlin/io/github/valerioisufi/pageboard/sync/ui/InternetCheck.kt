package io.github.valerioisufi.pageboard.sync.ui

import androidx.compose.runtime.Composable
import io.github.valerioisufi.pageboard.sync.ConnectionMeasure
import io.github.valerioisufi.pageboard.sync.NetworkReport
import io.github.valerioisufi.pageboard.sync.lan.LanCheck
import io.github.valerioisufi.pageboard.sync.protocol.ExperimentalSyncApi
import io.github.valerioisufi.pageboard.sync.ui.generated.resources.Res
import io.github.valerioisufi.pageboard.sync.ui.generated.resources.sync_check_internet_addresses
import io.github.valerioisufi.pageboard.sync.ui.generated.resources.sync_check_internet_authorized
import io.github.valerioisufi.pageboard.sync.ui.generated.resources.sync_check_internet_bytes
import io.github.valerioisufi.pageboard.sync.ui.generated.resources.sync_check_internet_closed
import io.github.valerioisufi.pageboard.sync.ui.generated.resources.sync_check_internet_connection
import io.github.valerioisufi.pageboard.sync.ui.generated.resources.sync_check_internet_direct_after
import io.github.valerioisufi.pageboard.sync.ui.generated.resources.sync_check_internet_failed
import io.github.valerioisufi.pageboard.sync.ui.generated.resources.sync_check_internet_no_addresses
import io.github.valerioisufi.pageboard.sync.ui.generated.resources.sync_check_internet_no_connections
import io.github.valerioisufi.pageboard.sync.ui.generated.resources.sync_check_internet_no_relay
import io.github.valerioisufi.pageboard.sync.ui.generated.resources.sync_check_internet_now_direct
import io.github.valerioisufi.pageboard.sync.ui.generated.resources.sync_check_internet_now_relay
import io.github.valerioisufi.pageboard.sync.ui.generated.resources.sync_check_internet_open
import io.github.valerioisufi.pageboard.sync.ui.generated.resources.sync_check_internet_relay_only
import io.github.valerioisufi.pageboard.sync.ui.generated.resources.sync_check_internet_relays
import io.github.valerioisufi.pageboard.sync.ui.generated.resources.sync_device_unnamed
import org.jetbrains.compose.resources.stringResource

/** The result of the check of the connection: the local network, and the internet when it is on. */
internal data class CheckResult(val lan: LanCheck?, val started: Boolean, val internet: InternetCheck? = null)

/**
 * What the network of the internet says of itself ([check]), with the names of the devices as the
 * memberships give them ([names], by device).
 */
@OptIn(ExperimentalSyncApi::class)
internal class InternetCheck(val check: NetworkReport, val names: Map<String, String>)

/** The lines of the internet in the report, each with whether it is fine. */
@OptIn(ExperimentalSyncApi::class)
@Composable
internal fun internetLines(internet: InternetCheck): List<Pair<String, Boolean>> = buildList {
    val check = internet.check
    add(
        if (check.relays.isEmpty()) stringResource(Res.string.sync_check_internet_no_relay) to false
        else stringResource(Res.string.sync_check_internet_relays, check.relays.joinToString(", ")) to true
    )
    add(
        if (check.addressKinds.isEmpty()) stringResource(Res.string.sync_check_internet_no_addresses) to true
        else stringResource(Res.string.sync_check_internet_addresses, check.addressKinds.joinToString(", ")) to true
    )
    if (check.connections.isEmpty()) add(stringResource(Res.string.sync_check_internet_no_connections) to true)
    for (measure in check.connections) add(connectionLine(measure, internet.names[measure.device]))
}

@OptIn(ExperimentalSyncApi::class)
@Composable
private fun connectionLine(measure: ConnectionMeasure, name: String?): Pair<String, Boolean> {
    val steps = buildList {
        measure.openMs?.let { add(stringResource(Res.string.sync_check_internet_open, duration(it))) }
        measure.authorizedMs?.let { add(stringResource(Res.string.sync_check_internet_authorized, duration(it))) }
        if (measure.openMs != null) {
            val directMs = measure.directMs
            add(
                if (directMs != null) stringResource(Res.string.sync_check_internet_direct_after, duration(directMs))
                else stringResource(Res.string.sync_check_internet_relay_only)
            )
            add(
                stringResource(
                    Res.string.sync_check_internet_bytes,
                    bytes(measure.relaySent), bytes(measure.relayReceived), bytes(measure.directSent), bytes(measure.directReceived)
                )
            )
        }
        val closed = measure.closedMs
        when {
            measure.error != null -> add(stringResource(Res.string.sync_check_internet_failed, measure.error.orEmpty()))
            closed != null -> add(stringResource(Res.string.sync_check_internet_closed, duration(closed)))
            measure.isDirect -> add(stringResource(Res.string.sync_check_internet_now_direct, measure.rttMs.toString()))
            measure.openMs != null -> add(stringResource(Res.string.sync_check_internet_now_relay, measure.rttMs.toString()))
        }
    }
    val device = name?.ifBlank { null } ?: stringResource(Res.string.sync_device_unnamed)
    val text = stringResource(
        Res.string.sync_check_internet_connection,
        device,
        measure.documentId.take(DOCUMENT_PREFIX),
        utcTime(measure.askedAt),
        steps.joinToString("; ")
    )
    return text to (measure.error == null)
}

/** The first characters of a document's identifier in the report: enough to tell two apart. */
private const val DOCUMENT_PREFIX = 8

/** [millis] as "820 ms" or "1.4 s". */
internal fun duration(millis: Long): String =
    if (millis < 1_000) "$millis ms" else "${millis / 1_000}.${(millis % 1_000) / 100} s"

/** [count] bytes as "512 B", "12.3 kB" or "3.1 MB". */
internal fun bytes(count: Long): String = when {
    count < 1_000 -> "$count B"
    count < 1_000_000 -> "${count / 1_000}.${(count % 1_000) / 100} kB"
    else -> "${count / 1_000_000}.${(count % 1_000_000) / 100_000} MB"
}

/** The time of [epochMillis] of the day in UTC, "14:03:27 UTC": the reports of two devices compare. */
internal fun utcTime(epochMillis: Long): String {
    val seconds = (epochMillis / 1_000).mod(86_400L)
    fun two(value: Long) = value.toString().padStart(2, '0')
    return "${two(seconds / 3_600)}:${two(seconds / 60 % 60)}:${two(seconds % 60)} UTC"
}
