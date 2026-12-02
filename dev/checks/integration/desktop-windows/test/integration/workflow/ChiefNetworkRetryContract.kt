package com.mindtravel.reduction.checks.desktopwindows.integration.workflow

import com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefNetworkRetry
import com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefTickets

import com.mindtravel.reduction.plugin.harness.legacy.node.engine.StaffResult

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.HttpStatusException
import com.mindtravel.reduction.data.storage.JdbcLedger
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CancellationException

internal fun verifyChiefNetworkRetry() {
    val delays = mutableListOf<Long>()
    val attempts = mutableListOf<Int>()
    val signal = CancelSignal()
    val retry = ChiefNetworkRetry(signal, {}, { attempts.add(it) }) { _, delay -> delays += delay }
    var calls = 0
    check(retry.run { if (++calls < 4) throw HttpStatusException(429,"rate limited"); "ok" } == "ok")
    check(calls == 4 && delays == listOf(15000L, 30000L, 60000L) && attempts == listOf(1,2,3))
    calls = 0
    check(runCatching { retry.run<Unit> { calls++; throw HttpStatusException(503,"busy") } }.exceptionOrNull() is ChiefNetworkRetry.Exhausted)
    check(calls == 4)
    calls = 0
    check(runCatching { retry.run<Unit> { calls++; throw HttpStatusException(401,"invalid credentials") } }.exceptionOrNull() is HttpStatusException)
    check(calls == 1)
    val stopped = ChiefNetworkRetry(signal, {}, {}) { token, _ -> token.cancel() }
    calls = 0
    check(runCatching { stopped.run<Unit> { calls++; throw java.net.SocketTimeoutException() } }.exceptionOrNull() is CancellationException)
    check(calls == 1)
    val directory = Files.createTempDirectory("chief-network-node-").toFile()
    try { verifyEmptyNetworkNode(directory) } finally { directory.deleteRecursively() }
}

private fun verifyEmptyNetworkNode(directory: File) {
    val store = com.mindtravel.reduction.app.desktophost.host.ChiefTickets(directory)
    val db = JdbcLedger(File(directory, "tickets.sqlite3"))
    val ticket = JSONObject().put("project", "test").put("root", directory.canonicalPath)
        .put("goal", "Synthetic summary").put("sources", JSONArray())
    val id = store.submit("synthetic-request", "synthetic-intent", ticket)
    val epoch = store.claim("test")!!.getInt("epoch")
    val item = JSONObject().put("node", "n1").put("id", "summary").put("kind", "text").put("subject", "Summary")
    val reason = ChiefNetworkRetry.Exhausted(java.io.EOFException("disconnected")).message!!
    val node = JSONObject().put("id", "n1").put("title", "Summarize").put("task", "Summarize").put("deps", JSONArray())
        .put("status", "partial").put("attempts", 1).put("output", "").put("stopReason", ChiefNetworkRetry.Exhausted.KIND)
        .put("staffResult", StaffResult("", ChiefNetworkRetry.Exhausted.KIND, reason).json())
    store.update(id) { t ->
        t.put("nodes", JSONArray().put(node)).put("phase", "Chief · Summarize")
            .put("deliveryProgress", JSONObject().put("fulfilled", JSONArray()).put("missing", JSONArray().put(item)))
    }
    check(!store.pauseEmptyNetworkNode(id, epoch + 1))
    db.transaction { sql ->
        sql.execute("CREATE TABLE staff_call(id TEXT PRIMARY KEY, ticket TEXT NOT NULL)")
        sql.execute("INSERT INTO staff_call VALUES('legacy',?)", id)
    }
    check(runCatching { com.mindtravel.reduction.app.desktophost.host.ChiefTickets(directory) }.isFailure)
    db.transaction { sql ->
        sql.execute("DROP TABLE staff_call")
        sql.execute("INSERT INTO workspace_call(id,operation,actor,ticket,node,epoch,attempt,name,fingerprint,slot,started,status,receipts,reserved) " +
            "VALUES('call','op','chief',?,'n1',1,1,'card','fixture','',0,'started','[]',1)", id)
    }
    check(!store.pauseEmptyNetworkNode(id, epoch))
    db.transaction { sql -> sql.execute("DELETE FROM workspace_call WHERE id='call'") }
    store.update(id) { it.put("deliveredCards", JSONObject().put("card", JSONObject())) }
    check(!store.pauseEmptyNetworkNode(id, epoch))
    store.update(id) { it.remove("deliveredCards"); it.getJSONArray("nodes").getJSONObject(0).put("stopReason", "failed") }
    check(!store.pauseEmptyNetworkNode(id, epoch))
    store.update(id) { it.getJSONArray("nodes").getJSONObject(0).put("stopReason", ChiefNetworkRetry.Exhausted.KIND) }
    check(store.pauseEmptyNetworkNode(id, epoch))
    val saved = com.mindtravel.reduction.app.desktophost.host.ChiefTickets(directory).detail(id)
    check(saved.getString("status") == "paused" && saved.getString("failedPhase") == "Chief · Summarize")
    check(saved.getString("error") == reason && saved.getString("failureKind") == ChiefNetworkRetry.Exhausted.KIND)
    check(saved.getJSONObject("deliveryProgress").getJSONArray("missing").getJSONObject(0).similar(item))
    check(!store.pauseEmptyNetworkNode(id, epoch))
}
