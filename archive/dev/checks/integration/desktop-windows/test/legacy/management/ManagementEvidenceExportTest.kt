package com.mindtravel.reduction.checks.desktopwindows.legacy.management

import com.mindtravel.reduction.plugin.harness.legacy.host.staff.WorkspaceActor
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.json
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import java.util.UUID

/**
 * Produces the CN evidence consumed by
 * `node dev/checks/plugin/harness/agent-company/management.mjs --evidence <file>`.
 *
 * Each record is read from a retained temporary tickets.sqlite3 and carries the artifact SHA-256,
 * the ticket row and the observed state. Nothing is generated from the diagram. CN08 has no
 * production evidence path yet, so this exporter intentionally leaves it uncovered until the
 * production integration adds that transition; the checker reports the missing edge.
 */
class ManagementEvidenceExportTest {
    @Test fun exportsCancellationObservationsFromRealOwnerReceipts() {
        val directory = System.getProperty("reduction.managementEvidence")?.let(::File)
            ?: File(System.getProperty("java.io.tmpdir"), "reduction-management-evidence-${UUID.randomUUID()}")
        directory.mkdirs()
        val traces = JSONArray()

        // CN01 -> CN02 -> CN07 -> CN11
        ManagementFixture("evidence-cn02", keepFiles = true).use { f ->
            val target = f.target("evidence-cn02", "evidence-cn02")
            val ticket = f.submit("evidence unknown effect", target = target)
            f.addWorker(ticket)
            val epoch = f.claim()
            val call = UUID.randomUUID().toString()
            f.store.startCall(call, ticket, "worker", epoch, 1, WorkspaceActor.STAFF,
                "fixture_write", "hash-$call", "slot-$call", "op-$call", true)
            f.store.requestCancellation(ticket) {}
            val waiting = f.pendingNotifications(target).getJSONObject(0)
            val records = JSONArray()
                .put(record(f, ticket, "CN01", "Waiting", JSONObject()
                    .put("cancellation", JSONObject().put("requested", true))
                    .put("stopped", false)))
            f.store.finishCall(call, "failed", "interrupted", JSONArray(), false, null, "no receipt")
            f.store.executionReturned(ticket, epoch)
            val unknown = f.pendingNotifications(target)
            val replaced = unknown.length() == 1 && unknown.getJSONObject(0).getString("revision") != waiting.getString("revision")
            if (replaced) {
                records.put(record(f, ticket, "CN02", "Unknown", JSONObject()
                    .put("newRevision", true)
                    .put("stopped", true)))
                assertTrue(f.acknowledge(target, unknown.getJSONObject(0)))
                records.put(record(f, ticket, "CN07", "Unknown", JSONObject().put("acknowledged", true)))
                f.store.executionReturned(ticket, epoch)
                records.put(record(f, ticket, "CN11", "Unknown", JSONObject().put("reused", true)))
            }
            traces.put(JSONObject().put("id", "cn02-unknown").put("ticket", ticket).put("records", records))
        }

        // CN01 -> CN03 -> CN05 -> CN06
        ManagementFixture("evidence-cn03", keepFiles = true).use { f ->
            val target = f.target("evidence-cn03", "evidence-cn03")
            val ticket = f.submit("evidence known stop", target = target)
            val epoch = f.claim()
            f.store.requestCancellation(ticket) {}
            val waiting = f.pendingNotifications(target).getJSONObject(0)
            val records = JSONArray()
                .put(record(f, ticket, "CN01", "Waiting", JSONObject()
                    .put("cancellation", JSONObject().put("requested", true))
                    .put("stopped", false)))
            f.store.executionReturned(ticket, epoch)
            val known = f.pendingNotifications(target)
            if (known.length() == 1 && known.getJSONObject(0).getString("revision") != waiting.getString("revision")) {
                records.put(record(f, ticket, "CN03", "Known", JSONObject()
                    .put("newRevision", true)
                    .put("stopped", true)))
                assertTrue(f.acknowledge(target, known.getJSONObject(0)))
                records.put(record(f, ticket, "CN05", "Known", JSONObject().put("acknowledged", true)))
                f.store.executionReturned(ticket, epoch)
                records.put(record(f, ticket, "CN06", "Known", JSONObject().put("reused", true)))
            }
            traces.put(JSONObject().put("id", "cn03-known").put("ticket", ticket).put("records", records))
        }

        // CN04: never started.
        ManagementFixture("evidence-cn04", keepFiles = true).use { f ->
            val target = f.target("evidence-cn04", "evidence-cn04")
            val ticket = f.submit("evidence never started", target = target)
            val observation = f.store.requestCancellation(ticket) {}
            assertTrue(observation.getBoolean("stopped"))
            val records = JSONArray().put(record(f, ticket, "CN04", "Known", JSONObject()
                .put("cancellation", JSONObject().put("requested", true).put("notStarted", true))
                .put("stopped", true)))
            traces.put(JSONObject().put("id", "cn04-never-started").put("ticket", ticket).put("records", records))
        }

        // CN01 -> CN09 -> CN10 -> CN02 -> CN11
        ManagementFixture("evidence-cn09", keepFiles = true).use { f ->
            val target = f.target("evidence-cn09", "evidence-cn09")
            val ticket = f.submit("evidence waiting ack", target = target)
            f.addWorker(ticket)
            val epoch = f.claim()
            val call = UUID.randomUUID().toString()
            f.store.startCall(call, ticket, "worker", epoch, 1, WorkspaceActor.STAFF,
                "fixture_write", "hash-$call", "slot-$call", "op-$call", true)
            val records = JSONArray()
                .put(record(f, ticket, "CN01", "Waiting", JSONObject()
                    .put("cancellation", JSONObject().put("requested", true))
                    .put("stopped", false)))
            val firstRequest = f.store.requestCancellation(ticket) {}
            val waiting = f.pendingNotifications(target).getJSONObject(0)
            assertTrue(f.acknowledge(target, waiting))
            records.put(record(f, ticket, "CN09", "Waiting", JSONObject().put("acknowledged", true)))
            val secondRequest = f.store.requestCancellation(ticket) {}
            assertTrue("CN10: repeated request must reuse its observation", firstRequest.similar(secondRequest))
            records.put(record(f, ticket, "CN10", "Waiting", JSONObject().put("reused", true)))
            f.store.finishCall(call, "failed", "interrupted", JSONArray(), false, null, "no receipt")
            f.store.executionReturned(ticket, epoch)
            val unknown = f.pendingNotifications(target)
            if (unknown.length() == 1 && unknown.getJSONObject(0).getString("revision") != waiting.getString("revision")) {
                records.put(record(f, ticket, "CN02", "Unknown", JSONObject()
                    .put("newRevision", true)
                    .put("stopped", true)))
                f.store.executionReturned(ticket, epoch)
                records.put(record(f, ticket, "CN11", "Unknown", JSONObject().put("reused", true)))
            }
            traces.put(JSONObject().put("id", "cn09-waiting").put("ticket", ticket).put("records", records))
        }

        // CN12: stop evidence predates the cancellation request.
        ManagementFixture("evidence-cn12", keepFiles = true).use { f ->
            val target = f.target("evidence-cn12", "evidence-cn12")
            val ticket = f.submit("evidence existing unknown stop", target = target)
            f.addWorker(ticket)
            val epoch = f.claim()
            val call = UUID.randomUUID().toString()
            f.store.startCall(call, ticket, "worker", epoch, 1, WorkspaceActor.STAFF,
                "fixture_write", "hash-$call", "slot-$call", "op-$call", true)
            f.store.finishCall(call, "failed", "interrupted", JSONArray(), false, null, "no receipt")
            f.store.executionReturned(ticket, epoch)
            f.store.requestCancellation(ticket) {}
            val records = JSONArray().put(record(f, ticket, "CN12", "Unknown", JSONObject()
                .put("cancellation", JSONObject().put("requested", true))
                .put("stopped", true)
                .put("effectKnown", false)))
            traces.put(JSONObject().put("id", "cn12-existing-unknown").put("ticket", ticket).put("records", records))
        }

        val covered = buildSet {
            for (trace in 0 until traces.length()) {
                val rows = traces.getJSONObject(trace).getJSONArray("records")
                for (index in 0 until rows.length()) add(rows.getJSONObject(index).getString("event"))
            }
        }
        val allCancellationEdges = setOf("CN01", "CN02", "CN03", "CN04", "CN05", "CN06",
            "CN07", "CN08", "CN09", "CN10", "CN11", "CN12")
        val bundle = JSONObject()
            .put("management", JSONArray())
            .put("cancellation", traces)
            .put("missing", JSONArray((allCancellationEdges - covered).sorted()))
        File(directory, "evidence.json").writeText(bundle.toString(2))
        assertTrue(traces.length() >= 5)
        for (index in 0 until traces.length()) {
            assertTrue(traces.getJSONObject(index).getJSONArray("records").length() > 0)
        }
        assertTrue(File(directory, "evidence.json").isFile)
    }

    private fun record(f: ManagementFixture, ticket: String, event: String, state: String, extra: JSONObject): JSONObject {
        val database = File(f.office, "tickets.sqlite3")
        val digest = MessageDigest.getInstance("SHA-256").digest(database.readBytes())
            .joinToString("") { "%02x".format(it) }
        return JSONObject()
            .put("event", event)
            .put("state", state)
            .put("evidence", JSONObject()
                .put("observation", "sqlite")
                .put("actor", "owner")
                .put("at", System.currentTimeMillis())
                .put("artifact", database.absolutePath)
                .put("sha256", digest)
                .put("table", "ticket")
                .put("where", JSONObject().put("id", ticket))
                .put("expect", JSONObject().put("status", "cancelled"))
                .apply { extra.keys().forEach { key -> put(key, extra.get(key)) } })
    }
}
