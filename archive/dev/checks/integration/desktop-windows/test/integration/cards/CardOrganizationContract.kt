package com.mindtravel.reduction.checks.desktopwindows.integration.cards

import com.mindtravel.reduction.app.desktophost.host.DesktopRuntime

import com.mindtravel.reduction.plugin.standard.cards.testCards
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.CardFiles



import com.mindtravel.reduction.runtime.api.card.CardWriteTarget
import com.mindtravel.reduction.plugin.standard.cards.tools.read

import com.mindtravel.reduction.plugin.harness.legacy.host.cards.CardOrganization

import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal fun verifyCardOrganization(temp:File){
    val cards=testCards(File(temp,"organizer"))
    val original = "%PDF-1.4\norganizer source\n%%EOF".toByteArray()
    val attachment = requireNotNull(cards.saveMedia(original, "pdf"))
    val heading=JSONArray().put(JSONObject().put("block",0).put("style","h2").put("reason","章节标题"))
    val source="""<!doctype html><html><body><p class="intro">原题</p><p><a href="https://example.test">参考</a></p><figure><img data-attachment="media:$attachment"></figure></body></html>"""
    val frozen=CardOrganization(source)
    check(frozen.catalog().length()==1)
    val p=frozen.preview(heading)
    check(cards.writeProgramCard("受保护的测试卡",source,"fixture"))
    check(cards.isProgramCard("受保护的测试卡"))
    check(runCatching { frozen.confirm(cards,"受保护的测试卡",p) }.exceptionOrNull()?.message=="该卡片受保护")
    check(cards.read("受保护的测试卡")==source)
    val drafts=CardFiles(DesktopRuntime.company, cards,File(temp,"organizer-exports"))
    val notes=cards.create("草稿识别/旧名","原文").value
    val base=checkNotNull(cards.document(notes))
    fun draft(ref:String,text:String) = drafts.draft(JSONArray(listOf(ref,base,text)))
    check(cards.rename(notes,"草稿识别/新名"))
    check(draft("草稿识别/旧名","编辑中") && drafts.pending(notes,base))
    drafts.clearDraft(notes,base,"另一窗口已提交的正文")
    check(drafts.pending(notes,base))
    drafts.clearDraft(notes,base,"编辑中")
    check(!drafts.pending(notes,base))
    val other=cards.create("草稿识别/新名","原文").value
    check(!draft("草稿识别/新名","重名不猜测"))
    check(draft(other,"只在第二张卡输入"))
    check(drafts.pending(other,base) && !drafts.pending(notes,base))
    check(p.result==source.replace("""<p class="intro">原题</p>""","""<h2 class="intro">原题</h2>"""))
    check(cards.save("演示",source,"fixture"))
    val bound=CardOrganization(source,CardWriteTarget.read(cards,"演示"))
    check(bound.confirm(cards,"演示",p)=="saved")
    check(bound.confirm(cards,"演示",p)=="already_in_place" && cards.purpose("演示")=="fixture")
    val mounted = cards.listAttachments("演示").single()
    check(cards.openOriginal(mounted.id).use { it.readBytes() }.contentEquals(original))
    check(cards.save("演示","他人所改"))
    check(bound.confirm(cards,"演示",p)=="saved" && cards.read("演示")=="他人所改")
    val target=CardWriteTarget.read(cards,"演示")
    val pending=CardOrganization(requireNotNull(target.source),target)
    val changed=pending.preview(JSONArray().put(JSONObject().put("block",0).put("text","整理后的文字").put("reason","措辞")))
    check(cards.rename(target.reference,"归档/演示"))
    check(runCatching { pending.confirm(cards,target.reference,changed) }.isFailure)
    check(cards.read(target.reference)=="他人所改" && cards.pathOf(target.reference)=="归档/演示")
    check(runCatching { frozen.confirm(cards,target.reference,p) }.exceptionOrNull()?.message?.contains("缺少原卡版本") == true)
    val markdown="原题\r\n\r\n[来源](https://example.test)\r\n"
    val md=CardOrganization(markdown)
    check(md.preview(heading).result=="## "+markdown)
    check(frozen.preview(JSONArray().put(JSONObject().put("block",0).put("text","<x>").put("reason","引文"))).result.contains("&lt;x&gt;"))
}
