package com.mindtravel.reduction.checks.desktopwindows.integration.cards

import com.mindtravel.reduction.runtime.workspace.objects



import com.mindtravel.reduction.runtime.loading.tool.CardSnapshot

import com.mindtravel.reduction.plugin.harness.legacy.host.staff.StaffDeliveries
import com.mindtravel.reduction.plugin.harness.legacy.host.cards.CardDeliveries

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Topic reuse must uniquely identify a release-checked card for the current plan. */
internal fun verifyReusedCardProofs(temp: File) {
    val dir = File(temp, "reuse-proof").apply { mkdirs() }
    val plan = JSONObject().put("id","card-slot").put("kind","card").put("subject","系列/Mika").put("plannedCard",true)
    val node = JSONObject().put("id","study").put("deliverables",JSONArray().put(plan))
    val ticket = JSONObject().put("id","research-ticket").put("goal","查重后整理 Mika 的原理，复用原卡，勿重复创建")
        .put("nodes",JSONArray().put(node))
    val calls = JSONArray()
    fun capture(id: String, title: String, nodeId: String = "study", tool: String = "card"): JSONObject {
        val src = CardSnapshot(title,"学习资料 $id",id,"",emptyList()) { error("no attachments") }
        CardDeliveries.record(dir,ticket,id,src)
        val receipt = JSONObject().put("kind","card").put("ref",id).put("revision",src.hash)
        val call = JSONObject().put("callId","call-" + calls.length()).put("tool",tool).put("status","ok")
            .put("slot","").put("node",nodeId).put("receipts",JSONArray().put(receipt))
        calls.put(call)
        return call
    }
    fun fulfilled() = StaffDeliveries.assess(ticket,dir,calls).getJSONArray("fulfilled").objects()
        .map { it.getJSONObject("receipt").getString("ref") }

    capture("wrong-topic","知识/MikaTools 资料")
    capture("sibling-delivery","知识/Mika 系列","different-node")
    capture("wrong-tool","知识/Mika 备忘",tool="web_search")
    check(fulfilled().isEmpty())
    val actual = capture("original","知识/Mika 的安卓后台操作与电脑接入")
    check(fulfilled() == listOf("original"))
    actual.put("status","withheld_ok")
    check(fulfilled().isEmpty())
    actual.put("status","ok")
    val first = ticket.getJSONObject("deliveredCards").getJSONObject("original")
    first.put("pendingRelease",true)
    check(fulfilled().isEmpty())
    first.remove("pendingRelease")
    ticket.put("goal","先查重，最终交付《系列/Mika》")
    check(fulfilled().isEmpty())
    ticket.put("goal","先查重，卡名为 Mika")
    check(fulfilled().isEmpty())
    ticket.put("goal","复用原卡 #card=00000000-0000-4000-8000-000000000001 核实 Mika")
    check(fulfilled().isEmpty())
    ticket.put("goal","核实 Mika 并复用已有卡")
    ticket.put("materials",JSONArray().put(JSONObject().put("kind","card").put("title","系列/Mika").put("key","selected")))
    check(fulfilled().isEmpty())
    ticket.remove("materials")
    check(fulfilled() == listOf("original"))
    ticket.put("goal","必须交付《系列/Mika》")
    check(fulfilled().isEmpty())
    ticket.put("goal","核实 Mika 并复用已有卡")
    val other = capture("second","旧资料/Mika 另一份")
    check(fulfilled().isEmpty()) // Two plausible originals require an explicit choice.
    other.put("status","failed")
    val duplicate = JSONObject(plan.toString()).put("id","another-slot")
    node.getJSONArray("deliverables").put(duplicate)
    check(fulfilled().isEmpty()) // An unlabelled receipt cannot choose between slots.
    node.getJSONArray("deliverables").remove(1)
    plan.put("subjectCardId","original")
    val impostor = capture("replacement","系列/Mika")
    actual.put("status","failed")
    check(fulfilled().isEmpty()) // A namesake cannot replace the original ID.
    actual.put("status","ok")
    check(fulfilled() == listOf("original")) // The ID also survives a subsequent rename.
    File(File(dir,"cards"),first.getString("sha256")).writeText("corrupt fixture")
    check(fulfilled().isEmpty())
    check(impostor.getString("status") == "ok")
}
