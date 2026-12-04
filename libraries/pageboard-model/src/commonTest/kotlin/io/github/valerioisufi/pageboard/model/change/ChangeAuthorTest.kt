package io.github.valerioisufi.pageboard.model.change

import io.github.valerioisufi.pageboard.model.Document
import io.github.valerioisufi.pageboard.platform.currentTimeMillis
import io.github.valerioisufi.pageboard.model.Stamp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json

/** The author of an operation: carried by the operation made here, checked on the ones received. */
class ChangeAuthorTest {

    @Test
    fun theOperationOfAChangeCarriesItsAuthor() {
        val session = DocumentSession(Document(), "ada")
        val operations = mutableListOf<Operation>()
        session.addObserver { operations += it.operation }
        session.submit(RenameDocument("Physics"), author = ChangeAuthor.Model("Claude"))
        session.submit(RenameDocument("Chemistry"))
        assertEquals(listOf(ChangeAuthor.Model("Claude"), null), operations.map { it.author })
        // Written as it travels and is stored, and read back
        val written = Json.encodeToString(Operation.serializer(), operations[0])
        assertEquals(operations[0], Json.decodeFromString(Operation.serializer(), written))
        assertNull(Json.decodeFromString(Operation.serializer(), Json.encodeToString(Operation.serializer(), operations[1])).author)
    }

    @Test
    fun anOperationReceivedWithAnAuthorNotWellFormedIsRefused() {
        val session = DocumentSession(Document(), "bob")
        fun operation(author: ChangeAuthor?) =
            Operation(OperationId("ada", 1), Stamp(currentTimeMillis(), 0, "ada"), RenameDocument("Physics"), author)
        assertTrue(session.admits(operation(null)))
        assertTrue(session.admits(operation(ChangeAuthor.Model("Claude"))))
        assertFalse(session.admits(operation(ChangeAuthor.Model(""))))
        assertFalse(session.admits(operation(ChangeAuthor.Model("x".repeat(ChangeAuthor.MAX_NAME_LENGTH + 1)))))
    }
}
