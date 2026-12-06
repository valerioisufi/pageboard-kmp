package io.github.valerioisufi.pageboard.sync.protocol

import io.github.valerioisufi.pageboard.platform.PageboardDesktop
import io.github.valerioisufi.pageboard.platform.SecureStore
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Each slot in [SecureStore] keeps its own [DeviceIdentity] (`docs/plans/replica-from-device-key.md`, phase 1). */
class DeviceIdentitySlotTest {

    @Test
    fun deviceIdentityUsesSeparateSecureStoreSlots() {
        val nonce = System.nanoTime()
        val slotA = "test-slot-a-$nonce"
        val slotB = "test-slot-b-$nonce"
        try {
            val a1 = DeviceIdentity.ofThisDevice(slotA)
            val b = DeviceIdentity.ofThisDevice(slotB)
            val a2 = DeviceIdentity.ofThisDevice(slotA)
            assertEquals(a1.publicKey, a2.publicKey)
            assertNotEquals(a1.publicKey, b.publicKey)
        } finally {
            SecureStore.write(slotA, null)
            SecureStore.write(slotB, null)
        }
    }

    @Test
    fun corruptedOrUnreadableSlotDoesNotOverwriteIdentity() {
        val nonce = System.nanoTime()
        val corruptedSlot = "test-corrupted-$nonce"
        val unreadableSlot = "test-unreadable-$nonce"
        val dir = File(PageboardDesktop.dataDirectory, "secure/$unreadableSlot")
        try {
            assertTrue(SecureStore.write(corruptedSlot, "corrupted-identity"))
            assertFailsWith<IllegalStateException> { DeviceIdentity.ofThisDevice(corruptedSlot) }
            assertEquals("corrupted-identity", SecureStore.read(corruptedSlot))

            assertTrue(dir.mkdirs())
            assertFailsWith<IllegalStateException> { DeviceIdentity.ofThisDevice(unreadableSlot) }
            assertTrue(dir.isDirectory)
        } finally {
            SecureStore.write(corruptedSlot, null)
            dir.deleteRecursively()
        }
    }
}
