package io.github.valerioisufi.pageboard.sync.lan

import io.github.valerioisufi.pageboard.model.BrushConfig
import io.github.valerioisufi.pageboard.model.StrokeElement
import io.github.valerioisufi.pageboard.model.InputToolType
import io.github.valerioisufi.pageboard.model.KotlinStrokeModeller
import io.github.valerioisufi.pageboard.model.StrokePoint
import io.github.valerioisufi.pageboard.model.StrokeTool
import io.github.valerioisufi.pageboard.model.change.AddElements
import io.github.valerioisufi.pageboard.store.InMemoryKeyValueStorage
import io.github.valerioisufi.pageboard.store.KeyValueDocumentStore
import io.github.valerioisufi.pageboard.store.OpenDocuments
import io.github.valerioisufi.pageboard.sync.InMemorySharedDocuments
import io.github.valerioisufi.pageboard.sync.ResourceFiles
import io.github.valerioisufi.pageboard.sync.StoreIdentity
import io.github.valerioisufi.pageboard.sync.SyncEngine
import io.github.valerioisufi.pageboard.sync.protocol.DeviceIdentity
import kotlin.math.cos
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * This machine sharing a document with another device (e.g. an application on a simulator): run
 * with `PAGEBOARD_HOST_PORT` set to the port to listen on; the invitation (with the address on
 * this machine) is printed, the document is shared for `PAGEBOARD_HOST_SECONDS` (60 by default).
 */
class RemoteHostTest {

    @Test
    fun sharesADocumentWithAnotherDevice() {
        val port = System.getenv("PAGEBOARD_HOST_PORT")?.toIntOrNull() ?: return
        val seconds = System.getenv("PAGEBOARD_HOST_SECONDS")?.toIntOrNull() ?: 60
        runBlocking(Dispatchers.Default) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val store = KeyValueDocumentStore(InMemoryKeyValueStorage(), scope = scope)
                val identity = StoreIdentity.of(store) { DeviceIdentity.generate() }
                val documents = OpenDocuments(store, Dispatchers.Default.limitedParallelism(1), scope)
                val noFiles = object : ResourceFiles {
                    override fun read(path: String): ByteArray? = null
                    override fun write(bytes: ByteArray, extension: String): String? = null
                }
                val engine = SyncEngine(documents, InMemorySharedDocuments(), scope, { "JVM host" }, noFiles, identity = identity)
                val transport = LanTransport(scope, port)
                transport.start()
                scope.launch { transport.incoming.collect { engine.accept(it) } }

                val document = store.createDocument("Appunti dal Mac")
                val open = assertNotNull(documents.open(document.id))
                val points = (0..60).map { i -> StrokePoint(30f + i * 2.5f, 100f + 25f * cos(i / 5f), 0.6f, i * 8L) }
                val brush = BrushConfig(tool = StrokeTool.PRESSURE_PEN, size = 1.2f, color = 0xFFE53935.toInt())
                val mesh = assertNotNull(KotlinStrokeModeller.buildMesh(points, brush, InputToolType.STYLUS))
                open.edit { session -> session.submit(AddElements.of(session.document.pages[0], listOf(StrokeElement(mesh = mesh, brushConfig = brush)))) }
                documents.close(open)

                val invitation = engine.invite(document.id, document.title, addresses = mapOf(LanTransport.NAME to "127.0.0.1:$port"))!!
                println("HOST invitation ${invitation.toLink()}")
                repeat(seconds) {
                    delay(1_000)
                    val peers = engine.peers.value.map { it.name }
                    if (peers.isNotEmpty()) println("HOST peers $peers")
                }
                engine.stop()
            } finally {
                scope.cancel()
            }
        }
    }
}
