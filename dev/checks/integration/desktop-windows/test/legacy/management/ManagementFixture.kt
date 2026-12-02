package com.mindtravel.reduction.checks.desktopwindows.legacy.management

import com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefNotificationTarget
import com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefTickets
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.json
import com.mindtravel.reduction.plugin.harness.legacy.host.workspace.WorkspaceQuestions
import com.mindtravel.reduction.runtime.workspace.objects

import com.mindtravel.reduction.plugin.harness.legacy.node.tasks.WorkOrders

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.sql.DriverManager
import java.util.UUID

/**
 * Real temporary SQLite ledgers for management tests. No user library, production database or
 * Gradle-owned build directory is used. Reopen re-creates the production stores exactly as a
 * process restart would, so receipts and versions are read back from disk.
 */
internal class ManagementFixture(private val label: String = "management", private val keepFiles: Boolean = false) : AutoCloseable {
    val root: File = Files.createTempDirectory("$label-").toFile()
    val workspace: String = File(root, "workspace").apply { mkdirs() }.canonicalPath
    val office: File = File(root, "office").apply { mkdirs() }
    private val ordersFile = File(root, "work-orders.sqlite3")

    var orders: WorkOrders = com.mindtravel.reduction.app.desktophost.host.WorkOrders(ordersFile)
        private set
    var store: ChiefTickets = com.mindtravel.reduction.app.desktophost.host.ChiefTickets(office, diagnostics = { null })
        private set
    var questions: WorkspaceQuestions = WorkspaceQuestions(store, orders)
        private set

    fun reopen() {
        orders = com.mindtravel.reduction.app.desktophost.host.WorkOrders(ordersFile)
        store = com.mindtravel.reduction.app.desktophost.host.ChiefTickets(office, diagnostics = { null })
        questions = WorkspaceQuestions(store, orders)
    }

    fun addQuestion(id: String, text: String = "question $id", project: String = "personal",
                    scope: String = workspace, recipient: String = "chief"): JSONObject {
        orders.saveQuestion(id, project, scope, text, JSONArray(listOf("yes", "no")), recipient, "")
        return orders.pendingQuestions(project, scope).single { it.getString("version") == id }
    }

    fun pending(project: String = "personal", scope: String = workspace): JSONArray =
        JSONArray(orders.pendingQuestions(project, scope))

    fun ids(items: JSONArray): List<String> = items.objects().map { it.getString("version") }

    fun target(turn: String = "turn-$label", origin: String = "origin-$label"): ChiefNotificationTarget =
        ChiefNotificationTarget(ChiefNotificationTarget.DESKTOP, turn, origin, 1)

    fun submit(goal: String, request: String = UUID.randomUUID().toString(), target: ChiefNotificationTarget? = null): String =
        store.submit(request, "management-fixture", JSONObject()
            .put("project", "personal").put("root", workspace).put("goal", goal)
            .put("sources", JSONArray()), target)

    fun addWorker(ticket: String) = store.update(ticket) { body ->
        body.put("nodes", JSONArray().put(JSONObject().put("id", "worker").put("actor", "staff")
            .put("status", "running").put("attempts", 1).put("title", "isolated management owner")
            .put("task", "isolated fixture only").put("deps", JSONArray())))
    }

    fun claim(project: String = "personal"): Int {
        val claimed = requireNotNull(store.claim(project))
        return claimed.getInt("epoch")
    }

    fun pendingNotifications(target: ChiefNotificationTarget): JSONArray =
        store.pendingNotifications(target.source, bindings())

    fun acknowledge(target: ChiefNotificationTarget, notice: JSONObject): Boolean =
        store.acknowledgeNotification(target.source, notice.getString("id"), bindings())

    fun bindings(): JSONArray = JSONArray().put(JSONObject().put("project", "personal").put("root", workspace))

    fun ordersCount(table: String): Long = count(ordersFile, table)

    fun ticketCount(table: String): Long = count(File(office, "tickets.sqlite3"), table)

    fun count(file: File, table: String): Long =
        DriverManager.getConnection("jdbc:sqlite:" + file.absolutePath).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT count(*) FROM $table").use { row ->
                    row.next()
                    row.getLong(1)
                }
            }
        }

    fun snapshot(file: File, table: String, columns: String = "*"): List<String> =
        DriverManager.getConnection("jdbc:sqlite:" + file.absolutePath).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT $columns FROM $table ORDER BY rowid").use { rows ->
                    buildList {
                        while (rows.next()) add(rows.getString(1))
                    }
                }
            }
        }

    override fun close() {
        if (!keepFiles) root.deleteRecursively()
    }
}
