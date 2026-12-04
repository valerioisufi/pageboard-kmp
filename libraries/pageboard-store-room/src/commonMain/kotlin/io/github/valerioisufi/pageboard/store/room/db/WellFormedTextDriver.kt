package io.github.valerioisufi.pageboard.store.room.db

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.SQLiteDriver
import androidx.sqlite.SQLiteStatement
import io.github.valerioisufi.pageboard.model.text.wellFormed

/**
 * The SQLite driver [driver], binding every text well formed (see [wellFormed]). The bundled driver
 * makes one letter of half a surrogate pair and the character after it, which is lost: in the JSON
 * of a change, the quote closing a string (see `docs/plans/damaged-texts.md`).
 */
internal class WellFormedTextDriver(private val driver: SQLiteDriver) : SQLiteDriver by driver {
    override fun open(fileName: String): SQLiteConnection = Connection(driver.open(fileName))

    private class Connection(private val connection: SQLiteConnection) : SQLiteConnection by connection {
        override fun prepare(sql: String): SQLiteStatement = Statement(connection.prepare(sql))
    }

    private class Statement(private val statement: SQLiteStatement) : SQLiteStatement by statement {
        override fun bindText(index: Int, value: String) = statement.bindText(index, wellFormed(value))
    }
}
