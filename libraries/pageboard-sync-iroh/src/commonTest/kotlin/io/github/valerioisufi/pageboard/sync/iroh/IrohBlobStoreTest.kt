package io.github.valerioisufi.pageboard.sync.iroh

import io.github.valerioisufi.pageboard.sync.DeduplicatingBlobCache
import io.github.valerioisufi.pageboard.sync.ResourceDownload
import io.github.valerioisufi.pageboard.sync.ResourceFiles
import io.github.valerioisufi.pageboard.sync.protocol.ExperimentalSyncApi
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalSyncApi::class)
class IrohBlobStoreTest {

    private class MemoryResourceFiles : ResourceFiles {
        private val files = mutableMapOf<String, ByteArray>()
        var writes = 0

        override fun read(path: String): ByteArray? = files[path]

        override fun write(bytes: ByteArray, extension: String): String {
            writes += 1
            val path = "mem://${writes}.${extension.ifEmpty { "bin" }}"
            files[path] = bytes.copyOf()
            return path
        }

        override fun exists(path: String): Boolean = path in files

        override fun receive(extension: String): ResourceDownload? = null
    }

    @Test
    fun blobsDeduplicateLocallyAndFetchContentAddressedOverIroh() = irohSyncTest { scope ->
        val first = IrohTransport(scope, IrohSecret.generate(), RelayConfig.NONE)
        val second = IrohTransport(scope, IrohSecret.generate(), RelayConfig.NONE)
        try {
            val firstAddr = first.start()
            val secondAddr = second.start()
            first.addLocalPeer(secondAddr)
            second.addLocalPeer(firstAddr)

            val payload = ByteArray(180_000) { (it * 31 % 251).toByte() }
            val h1 = first.blobs.put(payload)
            val h2 = first.blobs.put(payload)
            assertEquals(h1, h2)
            assertEquals(64, h1.length)
            assertTrue(first.blobs.has(h1))
            assertFalse(second.blobs.has(h1))
            assertContentEquals(payload, first.blobs.get(h1))

            // DeduplicatingBlobCache writes duplicate bytes once across documents
            val resourceFiles = MemoryResourceFiles()
            val cache = DeduplicatingBlobCache(resourceFiles, first.blobs)
            val firstPair = cache.putAndWrite(payload, "png")!!
            val secondPair = cache.putAndWrite(payload, "png")!!
            assertEquals(firstPair.first, secondPair.first)
            assertEquals(firstPair.second, secondPair.second)
            assertEquals(1, resourceFiles.writes)

            // Remote peer fetches verified BLAKE3 blob over pageboard/blobs/1
            val fetched = second.blobs.fetch(firstAddr, h1)
            assertContentEquals(payload, fetched)
            assertTrue(second.blobs.has(h1))

            // Unknown hash returns null cleanly rather than corrupting state
            val missingHash = first.blobs.hash("not stored anywhere".encodeToByteArray())
            assertNull(second.blobs.fetch(firstAddr, missingHash))
        } finally {
            first.close()
            second.close()
        }
    }
}
