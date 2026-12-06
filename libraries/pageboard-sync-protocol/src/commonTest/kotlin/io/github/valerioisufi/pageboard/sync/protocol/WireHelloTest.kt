package io.github.valerioisufi.pageboard.sync.protocol

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.cbor.Cbor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WireHelloTest {
    @Serializable
    private class FutureHello(
        val minWireVersion: Int,
        val maxWireVersion: Int,
        val tag: String,
        val capabilities: Set<String> = emptySet(),
        val futureField: String = "ignored"
    )

    @Test
    fun roundTripAndNegotiation() {
        val local = WireHello(minWireVersion = 2, maxWireVersion = 3, tag = "doc-tag", capabilities = setOf("mls-v1"))
        val decoded = assertNotNull(WireHello.decode(local.encode()))
        assertEquals(local, decoded)

        assertEquals(2, WireHello(tag = "a").negotiate(WireHello(minWireVersion = 1, maxWireVersion = 3, tag = "a")))
        assertNull(WireHello(minWireVersion = 2, maxWireVersion = 2, tag = "a").negotiate(WireHello(minWireVersion = 3, maxWireVersion = 4, tag = "a")))
        assertNull(WireHello(minWireVersion = 3, maxWireVersion = 2, tag = "a").negotiate(WireHello(tag = "a")))
    }

    @OptIn(ExperimentalSerializationApi::class)
    @Test
    fun ignoresUnknownKeysAndRejectsOversizeOrDeepNesting() {
        val future = Cbor.encodeToByteArray(FutureHello.serializer(), FutureHello(2, 2, "tag-x", setOf("c1")))
        val decoded = assertNotNull(WireHello.decode(future))
        assertEquals("tag-x", decoded.tag)
        assertEquals(setOf("c1"), decoded.capabilities)

        assertNull(WireHello.decode(ByteArray(WireHello.MAX_SIZE + 1)))
        assertNull(WireHello.decode(ByteArray(64) { 0x81.toByte() }))
        assertFalse(cborNestsWithin(ByteArray(0), 4))
    }
}
