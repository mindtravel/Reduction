package com.mindtravel.reduction.plugin.harness.legacy.host.cards

import com.mindtravel.reduction.plugin.harness.legacy.host.staff.json
import com.mindtravel.reduction.runtime.api.card.CardWriteTarget

import com.mindtravel.reduction.runtime.loading.tool.WorkspaceCardLibrary
import org.commonmark.node.Heading
import org.commonmark.node.Paragraph
import org.commonmark.node.Text
import org.commonmark.parser.IncludeSourceSpans
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Entities
import org.jsoup.nodes.TextNode
import org.jsoup.parser.Parser
import java.security.MessageDigest
import java.util.UUID

/** Edit ranges in a frozen document. Rich content, links and attachments stay outside editable ranges. */
internal class CardOrganization(private val original:String, private val target:CardWriteTarget? = null) {
    private data class Block(val start:Int,val end:Int,val style:String,val text:String,
                             val inner:String,val opening:String?,val closing:String?)
    private val styles=setOf("p","h1","h2","h3","h4","h5","h6")
    private val blocks=if(Regex("""^\s*(?:<!doctype\s+html\b|<html\b)""",RegexOption.IGNORE_CASE).containsMatchIn(original))htmlBlocks() else markdownBlocks()

    private fun htmlBlocks():List<Block> {
        val doc=Parser.htmlParser().setTrackPosition(true).parseInput(original,"")
        return doc.body().select("p,h1,h2,h3,h4,h5,h6").mapNotNull { el ->
            val open=el.sourceRange();val close=el.endSourceRange()
            if(!open.isTracked || open.isImplicit || !close.isTracked || close.isImplicit ||
                el.childNodes().any { it !is TextNode } || el.parents().any { it.tagName() in setOf("pre","code","table","figure","template","svg") })return@mapNotNull null
            val text=el.wholeText()
            if(text.isBlank() || open.endPos()>close.startPos())return@mapNotNull null
            Block(open.startPos(),close.endPos(),el.normalName(),text,original.substring(open.endPos(),close.startPos()),
                original.substring(open.startPos(),open.endPos()),original.substring(close.startPos(),close.endPos()))
        }
    }

    private fun markdownBlocks():List<Block> {
        val doc=org.commonmark.parser.Parser.builder().includeSourceSpans(IncludeSourceSpans.BLOCKS).build().parse(original)
        return generateSequence(doc.firstChild) { it.next }.mapNotNull { node ->
            val style=when(node){is Heading->"h"+node.level;is Paragraph->"p";else->return@mapNotNull null}
            val span=node.sourceSpans.singleOrNull() ?: return@mapNotNull null
            val child=node.firstChild as? Text ?: return@mapNotNull null
            if(child.next!=null || child.literal.isBlank())return@mapNotNull null
            val raw=original.substring(span.inputIndex,span.inputIndex+span.length)
            val inner=if(node is Heading)raw.replaceFirst(Regex("^#{1,6}[ \\t]+"),"") else raw
            if(inner!=child.literal)return@mapNotNull null
            Block(span.inputIndex,span.inputIndex+span.length,style,child.literal,inner,null,null)
        }.toList()
    }

    fun catalog()=JSONArray(blocks.mapIndexed { index,b -> JSONObject().put("block",index).put("style",b.style).put("text",b.text) })

    data class Preview(val diff:JSONArray,val result:String,val revision:String)

    fun preview(changes:JSONArray):Preview {
        require(changes.length()<=blocks.size)
        val seen=mutableSetOf<Int>()
        val replacements=mutableListOf<Pair<Block,String>>()
        val diffs=JSONArray()
        for(i in 0 until changes.length()){
            val change=changes.getJSONObject(i)
            require(change.keys().asSequence().all { it in setOf("block","style","text","reason") })
            val index=change.get("block")
            require(index is Int && index in blocks.indices && seen.add(index)) { "提案引用了未知或重复段落" }
            val block=blocks[index]
            val style=if(change.has("style"))change.getString("style") else block.style
            val text=if(change.has("text"))change.getString("text") else block.text
            val reason=change.getString("reason").trim()
            require(style in styles && text.isNotBlank() && reason.length in 1..1000)
            if(text==block.text && style==block.style)continue
            val body=if(block.opening!=null){
                val open=if(style==block.style)block.opening else block.opening.replaceFirst(Regex("^<[A-Za-z0-9]+"),"<$style")
                val close=if(style==block.style)block.closing!! else block.closing!!.replaceFirst(Regex("^</[A-Za-z0-9]+"),"</$style")
                open+(if(text==block.text)block.inner else Entities.escape(text))+close
            } else {
                require('\n' !in text && '\r' !in text) { "Markdown 单行段落需保留边界" }
                val prefix=if(style=="p")"" else "#".repeat(style.substring(1).toInt())+" "
                val escaped=if(text==block.text)block.inner else buildString { for(c in text){
                    if(c.code in 33..126 && !c.isLetterOrDigit())append('\\')
                    append(c)
                } }
                prefix+escaped
            }
            replacements+=block to body
            diffs.put(JSONObject().put("block",index).put("beforeStyle",block.style).put("afterStyle",style)
                .put("before",block.text).put("after",text).put("reason",reason))
        }
        val result=StringBuilder(original)
        for((block,body) in replacements.sortedByDescending { it.first.start })result.replace(block.start,block.end,body)
        val after=result.toString()
        val revision=MessageDigest.getInstance("SHA-256").digest(JSONArray(listOf(original,after,diffs)).toString().toByteArray()).joinToString("") { "%02x".format(it) }
        return Preview(diffs,after,revision)
    }

    fun confirm(cards:WorkspaceCardLibrary,name:String,p:Preview):String = synchronized(cards) {
        require(!cards.isProgramCard(name)) { "该卡片受保护" }
        val baseline=requireNotNull(target) { "此整理提案缺少原卡版本，请重新选择资料并生成提案" }
        require(baseline.cardId != null && baseline.source == original &&
            (name == baseline.cardId || cards.resolve(name)?.id?.value == baseline.cardId)) { "整理目标与原卡不符" }
        cards.agentEditable(baseline.reference)
        val already=cards.document(baseline.reference) == cards.normalizeDocument(p.result)
        val operation=UUID.nameUUIDFromBytes(JSONArray(listOf("card-organization",baseline.scope,baseline.cardId,
            baseline.revision,p.revision)).toString().toByteArray(Charsets.UTF_8)).toString()
        val result=JSONObject(cards.submitCardWrite(baseline.request(p.result,operation))).getString("status")
        check(result == "saved") { "卡片在提案之后已有变化，请核对新版（$result）" }
        if(already) "already_in_place" else "saved"
    }
}
