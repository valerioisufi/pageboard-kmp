package io.github.valerioisufi.pageboard.sync.ui

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runDesktopComposeUiTest
import io.github.valerioisufi.pageboard.sync.ConnectionMeasure
import io.github.valerioisufi.pageboard.sync.NetworkReport
import io.github.valerioisufi.pageboard.sync.protocol.ExperimentalSyncApi
import java.util.Locale
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** The lines of the internet in the report of the check (docs/plans/internet-sync.md, phase 7). */
@OptIn(ExperimentalTestApi::class, ExperimentalSyncApi::class)
class InternetCheckTest {

    @BeforeTest
    fun setUp() {
        Locale.setDefault(Locale.US)
    }

    @Test
    fun theReportSaysTheRelayTheKindsOfAddressesAndEachConnection() = runDesktopComposeUiTest {
        // 2026-11-27 14:03:27 UTC
        val asked = 1_795_788_207_000L
        val report = NetworkReport(
            relays = listOf("https://relay.example.org"),
            addressKinds = listOf("IPv4 private ×2", "IPv6 public"),
            connections = listOf(
                ConnectionMeasure(
                    "device-ada", "0123456789abcdef", asked, openMs = 820, authorizedMs = 1_140, directMs = 1_460,
                    relaySent = 12_300, relayReceived = 8_000, directSent = 3_100_000, directReceived = 512, rttMs = 24, isDirect = true
                ),
                ConnectionMeasure("device-bob", "fedcba9876543210", asked + 60_000, openMs = 900, relaySent = 2_000, relayReceived = 1_500, rttMs = 180),
                ConnectionMeasure("unknown", "0123456789abcdef", asked + 120_000, closedMs = 15_000, error = "No answer from 5f3a")
            )
        )
        var lines = emptyList<Pair<String, Boolean>>()
        setContent { lines = internetLines(InternetCheck(report, mapOf("device-ada" to "Ada's iPad", "device-bob" to "Bob"))) }
        waitForIdle()
        assertEquals(
            listOf(
                "Over the internet, this device reached the relay https://relay.example.org." to true,
                "Its direct addresses: IPv4 private ×2, IPv6 public." to true,
                "To Ada's iPad about 01234567 at 14:03:27 UTC: open in 820 ms; authorized in 1.1 s; direct after 1.4 s; " +
                    "relay 12.3 kB sent, 8.0 kB received; direct 3.1 MB sent, 512 B received; direct now, 24 ms." to true,
                "To Bob about fedcba98 at 14:04:27 UTC: open in 900 ms; through the relay only; " +
                    "relay 2.0 kB sent, 1.5 kB received; direct 0 B sent, 0 B received; through the relay now, 180 ms." to true,
                "To A device about 01234567 at 14:05:27 UTC: failed: No answer from 5f3a." to false
            ),
            lines
        )
    }

    @Test
    fun withoutRelayNorConnectionsTheReportSaysSo() = runDesktopComposeUiTest {
        var lines = emptyList<Pair<String, Boolean>>()
        setContent { lines = internetLines(InternetCheck(NetworkReport(emptyList(), emptyList(), emptyList()), emptyMap())) }
        waitForIdle()
        assertEquals(listOf(false, true, true), lines.map { it.second })
        assertEquals("It opened no connection over the internet yet.", lines.last().first)
    }
}
