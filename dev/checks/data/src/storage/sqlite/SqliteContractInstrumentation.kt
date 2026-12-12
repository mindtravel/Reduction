package com.mindtravel.reduction.sqlcontract

import android.app.Activity
import android.app.Instrumentation
import android.os.Build
import android.os.Bundle
import com.mindtravel.reduction.platform.android.app.AndroidSqliteDatabase
import com.mindtravel.reduction.data.sqlite.SqliteContractCases
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Store
import com.mindtravel.reduction.plugin.harness.superagent.core.KotlinReplaySession
import com.mindtravel.reduction.plugin.harness.superagent.core.SuperAgentCoreReplayContract
import com.mindtravel.reduction.plugin.harness.superagent.core.MemoryRepositories
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import java.io.File
import java.lang.reflect.InvocationTargetException
import java.nio.file.Files

/** Test-only APK: the exact production Android driver and Kotlin core, in isolated app storage. */
class SqliteContractInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }
    override fun onStart() {
        val root = Files.createTempDirectory(targetContext.cacheDir.toPath(), "sqlite-native-").toFile().canonicalFile
        require(root.parentFile == targetContext.cacheDir.canonicalFile)
        val passed = JSONArray()
        val traces = JSONObject()
        val report = JSONObject().put("backend", "android-native-sqlite").put("sdk", Build.VERSION.SDK_INT)
            .put("package", targetContext.packageName).put("checks", passed).put("sqliteTraces", traces)
        var failure: Throwable? = null
        try {
            AndroidSqliteDatabase(File(root, "version.sqlite3")).use { database ->
                report.put("sqlite", database.withSession { it.query("SELECT sqlite_version()").single().text(0) })
            }
            for (id in SqliteContractCases.ids) {
                val trace = SqliteContractCases.runCase(id, root) { file, callback -> AndroidSqliteDatabase(file, report = callback) }
                traces.put(id, JSONArray(trace.map { JSONObject(it) }))
                passed.put(id)
            }
            val methods = SuperAgentCoreReplayContract::class.java.methods.filter { it.isAnnotationPresent(Test::class.java) }.sortedBy { it.name }
            check(methods.size == 20)
            for (persistent in listOf(false, true)) for (method in methods) {
                val suite = object : SuperAgentCoreReplayContract() {
                    override fun open(initial: JSONObject): ReplaySession = KotlinReplaySession(initial,
                        if (persistent) Store(AndroidSqliteDatabase(File(root, method.name + ".sqlite3"))) else MemoryRepositories())
                }
                try { method.invoke(suite) } catch (wrapped: InvocationTargetException) { throw wrapped.targetException }
                passed.put((if (persistent) "sqlite:" else "memory:") + method.name)
            }
            check(passed.length() == 55)
            report.put("status", "passed")
        } catch (error: Throwable) {
            failure = error
            report.put("status", "failed").put("error", error.stackTraceToString())
        } finally {
            report.put("count", passed.length())
            report.put("sourceManifest", JSONObject(targetContext.assets.open("source-manifest.json").bufferedReader().use { it.readText() }))
            File(targetContext.filesDir, "sqlite-contract-result.json").writeText(report.toString(2))
            require(root.parentFile == targetContext.cacheDir.canonicalFile && root.name.startsWith("sqlite-native-"))
            if (failure == null) check(root.deleteRecursively())
        }
        finish(if (failure == null) Activity.RESULT_OK else Activity.RESULT_CANCELED,
            Bundle().apply { putString("result", report.toString()) })
    }
}
