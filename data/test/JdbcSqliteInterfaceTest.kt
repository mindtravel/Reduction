package com.mindtravel.reduction.data

import com.mindtravel.reduction.data.sqlite.SqliteContractCases
import com.mindtravel.reduction.data.storage.sqlite.JdbcSqliteDatabase
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class JdbcSqliteInterfaceTest {
    @get:Rule val directory = TemporaryFolder()
    private fun run(id: String) {
        val trace = SqliteContractCases.runCase(id, directory.root) { file, report ->
            JdbcSqliteDatabase(file, report = report)
        }
        System.getProperty("sqliteContractEvidence")?.let { output ->
            val root = File(output).apply { mkdirs() }
            File(root, "$id.json").writeText(JSONObject().put("case", id).put("backend", "jdbc")
                .put("trace", JSONArray(trace)).toString(2))
        }
    }
    @Test fun sql01ParameterTypes() = run("SQL01")
    @Test fun sql02NumericComparison() = run("SQL02")
    @Test fun sql03NullEmptyAndZero() = run("SQL03")
    @Test fun sql04IntegerAndRealPrecision() = run("SQL04")
    @Test fun sql05BlobCopies() = run("SQL05")
    @Test fun sql06BoundTextAndColumns() = run("SQL06")
    @Test fun sql07NestedRollback() = run("SQL07")
    @Test fun sql08PhysicalCommitAndCallbackFailure() = run("SQL08")
    @Test fun sql09OuterRollback() = run("SQL09")
    @Test fun sql10SessionLifetimeAndThread() = run("SQL10")
    @Test fun sql11CursorAndDatabaseClosure() = run("SQL11")
    @Test fun sql12TransactionsSerialize() = run("SQL12")
    @Test fun sql13InvalidParametersRejectBeforeWriting() = run("SQL13")
    @Test fun sql14ReturningStatementsUseQuery() = run("SQL14")
    @Test fun sql15EmptyDatabaseHasNoPlatformTables() = run("SQL15")
}
