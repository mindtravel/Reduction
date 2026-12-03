package com.mindtravel.reduction.data.storage

import com.mindtravel.reduction.runtime.api.storage.LedgerSql

import com.mindtravel.reduction.runtime.api.storage.LedgerConnection

import java.io.File
import java.sql.DriverManager

class JdbcLedger(private val file: File) : LedgerConnection {
    override fun <T> transaction(work: (LedgerSql) -> T): T {
        file.absoluteFile.parentFile.mkdirs()
        DriverManager.getConnection("jdbc:sqlite:" + file.absolutePath).use { connection ->
            connection.createStatement().use { tx ->
                tx.execute("PRAGMA busy_timeout=15000")
                tx.execute("PRAGMA journal_mode=WAL")
                tx.execute("BEGIN IMMEDIATE")
                val result = try {
                    work(object : LedgerSql {
                        override fun execute(sql: String, vararg values: String) {
                            connection.prepareStatement(sql).use { statement ->
                                values.forEachIndexed { i, value -> statement.setString(i + 1, value) }
                                statement.execute()
                            }
                        }
                        override fun scan(sql: String, vararg values: String, visit: (List<String>) -> Unit) =
                            connection.prepareStatement(sql).use { statement ->
                                values.forEachIndexed { i, value -> statement.setString(i + 1, value) }
                                statement.executeQuery().use { rows ->
                                    val count = rows.metaData.columnCount
                                    while (rows.next()) visit((1..count).map { rows.getString(it) })
                                }
                            }
                    })
                } catch (error: Throwable) {
                    tx.execute("ROLLBACK")
                    throw error
                }
                tx.execute("COMMIT")
                return result
            }
        }
    }
}
