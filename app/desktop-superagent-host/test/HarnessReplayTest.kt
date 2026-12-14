package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceSummaryTool
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.permissions.WorkspaceSummaries
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Rule
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Reuses the same beta fixture in both source snapshots. No user profile or network. */
class HarnessReplayTest {
    private val host = BetaDispatchIntegrationTest()
    @get:Rule val folder = host.folder

    private fun dispatch(edge: String, shortName: String?, invalidWorkspace: Boolean = false): JSONObject {
        val fixture = host.fixture(edge)
        return fixture.use {
            val gateway = fixture.gateway
            gateway.scriptedTurn = { prompt ->
                val decision = JSONObject().put("kind","accept").put("trigger_id",prompt.getString("trigger_id"))
                    .put("title","Fairy2i 论文对照").put("acknowledgement","正在整理这篇论文。")
                if ("worktree_name" in gateway.routeFields) decision.putOpt("worktree_name",shortName)
                if (invalidWorkspace) decision.put("workspaces",JSONArray().put("not-granted"))
                val args = JSONObject().put("decisions",JSONArray().put(decision))
                MasterTurn(args.toString(),"收到","收到")
            }
            try {
                fixture.submit("请帮我整理 Fairy2i 论文")
                val deadline = System.nanoTime() + 20_000_000_000L
                var result: JSONObject?
                do {
                    result = fixture.masterToolResults().firstNotNullOfOrNull {
                        runCatching { JSONObject(it.toString()).optJSONArray("results")?.optJSONObject(0) }.getOrNull()
                    }
                    if (result == null) Thread.sleep(25)
                } while (result == null && System.nanoTime() < deadline)
                checkNotNull(result) { "Missing stored route receipt for $edge" }
                val tickets = fixture.tickets()
                val ticket = tickets.singleOrNull()
                return@use JSONObject().put("edge",edge).put("tickets",tickets.size)
                    .put("asksForDirectory","worktree_name" in gateway.routeFields)
                    .put("accepted",result.optString("decision")=="accept")
                    .put("workspaceRefused","未授权" in result.optString("refused"))
                    .put("hostNamed",ticket!=null && File(ticket.execution!!.directory).name=="ticket-"+ticket.id.take(12))
            } finally { gateway.workerGate.countDown() }
        }
    }

    @Test fun replay() {
        val evidence = JSONArray()
        evidence.put(dispatch("DR01","fairy2i-bilingual"))
        evidence.put(dispatch("DR02",null))
        evidence.put(dispatch("DR03","sample",invalidWorkspace=true))
        val file = folder.newFile("summaries.json")
        val store = WorkspaceSummaries(file)
        store.replace("demo","旧简介",1L)
        val tool = WorkspaceSummaryTool(store,"demo") { 2L }
        val before = file.readBytes()
        val refusal = try {
            tool.executeWithOutcome(JSONObject().put("text","文".repeat(245)).toString())
        } catch (_: IllegalArgumentException) { null }
        evidence.put(JSONObject().put("edge","DR04").put("unchanged",before.contentEquals(file.readBytes()))
            .put("explicitFailure",refusal?.status==ToolExecution.Status.FAILED)
            .put("noRetry",refusal?.text?.let { JSONObject(it).opt("retry") == false } == true))
        tool.executeWithOutcome(JSONObject().put("text","更新后的简介").toString())
        evidence.put(JSONObject().put("edge","DR05").put("saved",store.read()["demo"]?.text=="更新后的简介"))
        File("build/harness-replay.json").writeText(evidence.toString())
        for (row in evidence.filterIsInstance<JSONObject>()) {
            val ok = when (row.getString("edge")) {
                "DR01", "DR02" -> row.getInt("tickets") == 1 && row.getBoolean("accepted") && row.getBoolean("hostNamed") && !row.getBoolean("asksForDirectory")
                "DR03" -> row.getInt("tickets") == 0 && row.getBoolean("workspaceRefused")
                "DR04" -> row.getBoolean("unchanged") && row.getBoolean("explicitFailure") && row.getBoolean("noRetry")
                else -> row.getBoolean("saved")
            }
            assertTrue("superagent-delivery.md $row", ok)
        }
    }
}
