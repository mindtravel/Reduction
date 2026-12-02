package com.mindtravel.reduction.superagent.contract

import com.mindtravel.reduction.data.sqlite.JdbcSqliteDatabase
import com.mindtravel.reduction.superagent.app.Store
import org.json.JSONObject
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File

/** Same 160 steps against real SQLite, including native commit/rollback and read-back. */
class SuperAgentPersistentConformanceTest : SuperAgentCoreReplayContract() {
    @get:Rule val directory = TemporaryFolder()
    override fun open(initial: JSONObject): ReplaySession =
        KotlinReplaySession(initial, Store(JdbcSqliteDatabase(File(directory.root, "superagent.sqlite3"))))
}
