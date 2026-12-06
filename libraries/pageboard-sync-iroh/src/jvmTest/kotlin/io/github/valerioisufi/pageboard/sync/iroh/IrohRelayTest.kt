package io.github.valerioisufi.pageboard.sync.iroh

import io.github.valerioisufi.pageboard.sync.protocol.Route
import io.github.valerioisufi.pageboard.sync.protocol.SyncException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.first

/** Two endpoints meeting through a relay, as devices on different networks do. */
class IrohRelayTest {

    /**
     * The relay of the tests (`dev_relay`, plain HTTP on the loopback) while [body] runs; with
     * [token], it admits only the devices giving it.
     */
    private fun withRelay(token: String? = null, body: (url: String) -> Unit) {
        val binary = assertNotNull(System.getProperty("pageboard.iroh.devRelay"), "the relay of the tests")
        val command = listOf(binary) + if (token != null) listOf("0", token) else emptyList()
        val process = ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        try {
            val url = assertNotNull(process.inputStream.bufferedReader().readLine(), "the address of the relay")
            body(url)
        } finally {
            process.outputStream.close()
            process.destroy()
        }
    }

    @Test
    fun twoEndpointsMeetThroughTheirRelayByIdentifierOnly() = withRelay { relay ->
        irohSyncTest { scope ->
            val first = IrohTransport(scope, IrohSecret.generate(), RelayConfig(listOf(relay)))
            val second = IrohTransport(scope, IrohSecret.generate(), RelayConfig(listOf(relay)))
            try {
                first.start()
                val address = second.start(timeoutMs = 10_000)
                assertTrue(relay in address, address)
                // What a device learns of another one: its identifier and its relay, no direct address
                val learned = address.split(' ').filter { ':' !in it || "://" in it }.joinToString(" ")
                val outgoing = first.connect(learned)
                val frame = ByteArray(300_000) { 7 }
                outgoing.send(frame)
                val incoming = second.incoming.first()
                assertContentEquals(frame, incoming.receive())
                assertNotEquals(Route.UNKNOWN, outgoing.route)
                outgoing.close()
                incoming.close()
            } finally {
                first.close()
                second.close()
            }
        }
    }

    @Test
    fun devicesMeetingThroughTheRelayKeepTheDocumentsTheSame() = withRelay { relay ->
        irohSyncTest { scope ->
            // What a device learns of another one: its identifier and its relay
            threeDevicesKeepTheDocumentTheSame(scope, RelayConfig(listOf(relay))) { device ->
                device.address.split(' ').filter { ':' !in it || "://" in it }.joinToString(" ")
            }
        }
    }

    @Test
    fun theConnectionsThroughTheRelayAreMeasured() = withRelay { relay ->
        irohSyncTest { scope -> connectionsAreMeasured(scope, RelayConfig(listOf(relay)), throughRelay = true) }
    }

    @Test
    fun membersReachEachOtherThroughTheRelayWithoutTheOwner() = withRelay { relay ->
        irohSyncTest { scope -> membersReachEachOtherWithoutTheOwner(scope, RelayConfig(listOf(relay))) }
    }

    @Test
    fun aRelayWithATokenAdmitsTheDevicesGivingIt() = withRelay(token = "secret of the relay") { relay ->
        irohSyncTest { scope ->
            fun transport(token: String?) = IrohTransport(scope, IrohSecret.generate(), RelayConfig(listOf(relay), token), connectTimeoutMs = 3_000)

            /** The address of [transport] as the others learn it: its identifier and its relay. */
            suspend fun learned(transport: IrohTransport) =
                transport.start().split(' ').filter { ':' !in it || "://" in it }.joinToString(" ")

            val admitted = transport("secret of the relay")
            val address = learned(admitted)
            val client = transport("secret of the relay").apply { start() }
            client.connect(address).send("through the relay".encodeToByteArray())
            assertEquals("through the relay", admitted.incoming.first().receive()?.decodeToString())

            // Without the token the relay refuses it: the device is not reached there
            val stranger = transport("another")
            stranger.start(timeoutMs = 3_000)
            assertFailsWith<SyncException> { stranger.connect(address) }
            listOf(admitted, client, stranger).forEach { it.close() }
        }
    }

    /** The store (`mailbox_store --dev`) beside [relay] with [token] while [body] runs, given its address. */
    private fun withStore(relay: String, token: String, body: (address: String) -> Unit) {
        val binary = assertNotNull(System.getProperty("pageboard.iroh.mailboxStore"), "the store of the tests")
        val process = ProcessBuilder(binary, "--dev", relay, token).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        try {
            body(assertNotNull(process.inputStream.bufferedReader().readLine(), "the address of the store"))
        } finally {
            process.outputStream.close()
            process.destroy()
        }
    }

    @Test
    fun devicesNeverOnlineTogetherMeetThroughTheStoreBesideTheRelay() = withRelay(token = "secret of the relay") { relay ->
        withStore(relay, "secret of the relay") { address ->
            irohSyncTest { scope ->
                // What the applications are given: the identifier of the store; its relay is theirs
                val store = address.substringBefore(' ')
                devicesNeverOnlineTogetherMeetThroughTheStore(scope, RelayConfig(listOf(relay), "secret of the relay"), store)
            }
        }
    }
}
