package io.github.valerioisufi.pageboard.sync.lan

import java.net.InetAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Multicast DNS on the network of the machine: run with `PAGEBOARD_MDNS_TESTS=1`. It needs a
 * network interface with multicast (e.g. Wi-Fi) and, on macOS, the permission of the process to
 * use the local network (System Settings > Privacy & Security > Local Network).
 */
class JmdnsLanDiscoveryTest {

    @Test
    fun twoDevicesFindEachOther() {
        if (System.getenv("PAGEBOARD_MDNS_TESTS") != "1") return
        runBlocking(Dispatchers.IO) {
            val one = JmdnsLanDiscovery()
            val other = JmdnsLanDiscovery()
            try {
                one.advertise("pageboard-test-one", 40001, mapOf("v" to "1", "t0" to "abc,def"))
                other.advertise("pageboard-test-other", 40002, mapOf("v" to "1"))
                val seen = withTimeout(20_000) { one.services.first { services -> services.any { it.name == "pageboard-test-other" } } }
                assertEquals(40002, seen.single { it.name == "pageboard-test-other" }.port)
                val found = withTimeout(20_000) { other.services.first { services -> services.any { it.name == "pageboard-test-one" } } }
                assertEquals("abc,def", found.single { it.name == "pageboard-test-one" }.attributes["t0"])
            } finally {
                one.close()
                other.close()
            }
        }
    }

    @Test
    fun resubscribingToServicesReplaysCachedPeersAndPortUpdates() = runBlocking {
        val state = MutableStateFlow(listOf(LanService("peer-a", "127.0.0.1", 41001, mapOf("v" to "8", "i" to "peer-a", "n" to "Peer A"))))
        val advertisedPorts = mutableListOf<Int>()
        val discovery = JmdnsLanDiscovery(
            address = InetAddress.getLoopbackAddress(),
            localAddress = { InetAddress.getLoopbackAddress() },
            createResponder = {
                object : MdnsResponder {
                    override fun advertise(name: String, port: Int, attributes: Map<String, String>) {
                        advertisedPorts += port
                    }

                    override val services: Flow<List<LanService>> = state.asStateFlow()

                    override fun close() = Unit
                }
            }
        )
        try {
            val firstSeen = discovery.services.first { it.isNotEmpty() }
            assertEquals(41001, firstSeen.single().port)

            // Re-advertise on a new port and update peer port, then collect services a second time
            discovery.advertise("self", 42001, mapOf("v" to "8"))
            state.value = listOf(LanService("peer-a", "127.0.0.1", 41002, mapOf("v" to "8", "i" to "peer-a", "n" to "Peer A")))
            val secondSeen = discovery.services.first { it.singleOrNull()?.port == 41002 }
            assertEquals(41002, secondSeen.single().port)
            assertEquals(listOf(42001), advertisedPorts)
        } finally {
            discovery.close()
        }
    }
}
