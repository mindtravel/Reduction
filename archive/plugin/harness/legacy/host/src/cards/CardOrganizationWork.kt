package com.mindtravel.reduction.plugin.harness.legacy.host.cards

import com.mindtravel.reduction.plugin.harness.legacy.host.staff.json
import com.mindtravel.reduction.plugin.harness.legacy.host.workspace.PersonalMaterials
import com.mindtravel.reduction.plugin.harness.legacy.host.workspace.TicketContext
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceCardLibrary
import org.json.JSONArray
import org.json.JSONObject

internal class CardOrganizationWork(private val materials:PersonalMaterials, private val context: (Int) -> TicketContext) {
    fun propose(project:String,root:String,refs:JSONArray,input:JSONObject,ask:(JSONObject)->String):JSONArray {
        val context=context(700)
        val frozen=mutableMapOf<Int,CardOrganization>()
        val catalogs=JSONArray()
        for(i in 0 until refs.length()){
            val ref=refs.getJSONObject(i)
            if(ref.getString("kind")!="card" || ref.optBoolean("approved") || !ref.optBoolean("editable"))continue
            val card=materials.frozenCard(project,root,ref)
            val catalog=card.catalog()
            if(catalog.length()==0)continue
            frozen[i]=card
            catalogs.put(JSONObject().put("card",i).put("title",ref.getString("title")).put("blocks",context.text("blocks/$i",catalog.toString())))
        }
        if(catalogs.length()==0)return JSONArray()
        val request=JSONObject(input.toString()).put("cards",catalogs).put("materials",materials.project(project,root,refs,context))
        val raw=context.complete(request, ask = ask).trim().removePrefix("```json").removeSuffix("```").trim()
        val proposals=JSONObject(raw).getJSONArray("cards")
        require(proposals.length()<=frozen.size)
        val result=JSONArray()
        for(i in 0 until proposals.length()){
            val item=proposals.getJSONObject(i)
            val slot=item.get("card")
            require(slot is Int) { "提案需要所选卡片的位置" }
            val card=frozen.remove(slot) ?: error("提案包含未授权或重复的卡片")
            val changes=item.getJSONArray("changes")
            val preview=card.preview(changes)
            if(preview.diff.length()>0)result.put(JSONObject().put("card",slot).put("title",refs.getJSONObject(slot).getString("title"))
                .put("revision",preview.revision).put("changes",changes).put("diff",preview.diff))
        }
        return result
    }

    fun confirm(project:String,root:String,t:JSONObject,slot:Int,revision:String,cards:WorkspaceCardLibrary):String {
        val proposals=t.getJSONArray("proposals")
        val proposal=(0 until proposals.length()).map(proposals::getJSONObject).single { it.getInt("card")==slot }
        require(proposal.getString("revision")==revision) { "整理提案已更新" }
        if(proposal.has("receipt"))return proposal.getString("receipt")
        val ref=(t.optJSONArray("organizationMaterials") ?: t.getJSONArray("materials")).getJSONObject(slot)
        val frozen=materials.frozenCard(project,root,ref)
        val preview=frozen.preview(proposal.getJSONArray("changes"))
        check(preview.revision==revision) { "提案与已查看的版本不符" }
        val receipt=frozen.confirm(cards,ref.getString("key"),preview)
        proposal.put("receipt",receipt).put("reviewedAt",System.currentTimeMillis())
        return receipt
    }
}
