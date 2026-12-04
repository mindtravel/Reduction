package com.mindtravel.reduction.platform.android

import android.content.Context
import com.mindtravel.reduction.platform.android.app.AndroidSqliteDatabase
import com.mindtravel.reduction.data.sqlite.SqliteContractCases
import org.json.JSONArray
import org.json.JSONObject
import java.nio.file.Files

internal fun verifyTypedSqlite(context: Context): String {
    val root = Files.createTempDirectory(context.cacheDir.toPath(), "typed-sqlite-").toFile().canonicalFile
    require(root.parentFile == context.cacheDir.canonicalFile)
    val passed = JSONArray()
    try {
        for (id in SqliteContractCases.ids) {
            SqliteContractCases.runCase(id, root) { file, report -> AndroidSqliteDatabase(file, report = report) }
            passed.put(id)
        }
        return JSONObject().put("status", "passed").put("backend", "android-native-sqlite")
            .put("cases", passed).put("count", passed.length()).toString()
    } finally {
        require(root.parentFile == context.cacheDir.canonicalFile && root.name.startsWith("typed-sqlite-"))
        check(root.deleteRecursively()) { "Could not remove the isolated SQLite fixture" }
    }
}
