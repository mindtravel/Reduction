package com.mindtravel.reduction

import com.mindtravel.reduction.core.journal.JdbcLedger
import com.mindtravel.reduction.personal.PersonalStore
import java.io.File

internal fun testLibrary(directory: File) = PersonalStore(JdbcLedger(File(directory, "personal.sqlite3")))

/** Fail at the real SQLite write boundary and allow the exact operation to be retried. */
internal fun blockPersonalWrites(directory: File, table: String, event: String = "INSERT"): AutoCloseable {
    require(table in setOf("records", "content_parts"))
    require(event in setOf("INSERT", "DELETE", "UPDATE"))
    val db = JdbcLedger(File(directory, "personal.sqlite3"))
    db.transaction { it.execute("CREATE TRIGGER stop_write BEFORE " + event + " ON " + table +
        " BEGIN SELECT RAISE(ABORT, 'simulated write failure'); END") }
    return AutoCloseable { db.transaction { it.execute("DROP TRIGGER stop_write") } }
}
