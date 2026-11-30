package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.core.settings.AgentDirectory
import com.mindtravel.reduction.core.settings.AppSettings
import com.mindtravel.reduction.core.settings.WorkspaceGrant
import com.mindtravel.reduction.core.tool.ToolExecution
import com.mindtravel.reduction.feature.chat.model.tools.ToolRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.io.File
import java.nio.file.Files
import java.util.UUID

/** Exercise the registered tool, live grants and stored bytes, rather than calling the pure component API. */
object CardComponentOperationsContract {
    @JvmStatic fun main(args: Array<String>) {
        val output=File(args.single()).absoluteFile
        val root=Files.createTempDirectory("card-component-tool-").toFile()
        val scenarios=JSONArray()
        try {
            val f=Fixture(root)
            fun record(name:String,event:String,result:ToolExecution,saved:Boolean=true) {
                check((result.status==ToolExecution.Status.SUCCEEDED)==saved) { "$name: ${result.text}" }
                val evidence=JSONObject().put("status",result.status.name).put("errorCode",result.errorCode).put("result",result.text)
                    .put("storedBody",f.body()).put("attachments",JSONArray(f.cards.listAttachments(f.id).map { it.id.value }))
                val observed=JSONObject().put("event",event).put("state",if(saved) "Saved" else "Rejected").put("evidence",evidence)
                scenarios.put(JSONObject().put("id",name).put("records",JSONArray().put(observed)))
            }
            val initialRef=f.ref("p")
            val wrapped=f.call(JSONObject().put("ref",initialRef).put("private",true))
            check(Jsoup.parse(f.body()).selectFirst("card-private > p")?.text()=="public")
            record("registered-wrap","CO01",wrapped)
            val unwrapped=f.call(JSONObject().put("ref",f.ref("card-private")).put("private",false))
            check(Jsoup.parse(f.body()).select("card-private").isEmpty())
            record("registered-unwrap","CO02",unwrapped)

            val group=JSONObject().put("components",JSONArray()
                .put(JSONObject().put("type","text").put("text","private group"))
                .put(JSONObject().put("type","private").put("components",JSONArray(f.media.map { ref ->
                    JSONObject().put("type","media").put("id",ref.id.value)
                }))))
            val grouped=f.call(group)
            val doc=Jsoup.parse(f.body())
            check(doc.select("card-private card-private img,card-private card-private audio,card-private card-private video").size==3)
            check(f.media.all { ref -> doc.select("card-private [data-attachment]").any { it.attr("data-attachment")=="media:${ref.id.value}" } })
            record("registered-nested-media","CO03",grouped)

            val ref=f.entries().first { it.getString("tag")=="p" && !it.getBoolean("private") }.getString("ref")
            val before=f.cards.resolve(f.id)
            f.grant=f.grant.copy(card=setOf("read"))
            for ((name,op) in listOf("wrap" to JSONObject().put("ref",ref).put("private",true),
                "unwrap" to JSONObject().put("ref",f.entries().first { it.getBoolean("privacyContainer") }.getString("ref")).put("private",false),
                "group" to group)) {
                val denied=f.call(op)
                check(denied.errorCode=="permission" && f.cards.resolve(f.id)==before)
                record("permission-$name","CO04",denied,false)
            }
            check(f.catalog.tools.single().spec.parameters.single { it.name=="do" }.fields.none { it.name in setOf("private","components") })
            f.grant=f.grant.copy(card=setOf("read","edit","export","deliver"))

            val stale=f.call(JSONObject().put("ref",initialRef).put("private",true))
            check(stale.status==ToolExecution.Status.FAILED && stale.text.contains("stale_ref") && f.cards.resolve(f.id)==before)
            record("stale-component","CO05",stale,false)

            val foreign=f.cards.create("Foreign/Original","foreign").value
            val foreignMedia=f.cards.attach(foreign,"foreign.png","image/png",byteArrayOf(1,2,3).inputStream())
            for (badId in listOf(foreignMedia.id.value,"0".repeat(32))) {
                val unsafe=JSONObject().put("components",JSONArray().put(JSONObject().put("type","private")
                    .put("components",JSONArray().put(JSONObject().put("type","media").put("id",badId)))))
                val denied=f.call(unsafe)
                check(denied.status==ToolExecution.Status.FAILED && denied.text.contains("附件不在此卡片") && f.cards.resolve(f.id)==before)
                record("foreign-media-$badId","CO06",denied,false)
            }

            for ((index,start) in listOf("<card-private>","<span data-card-privacy='note'>").withIndex()) {
                val end=if(index==0) "</card-private>" else "</span>"
                f.reset("<p>public ${start}original note$end</p>")
                val exact=f.call(JSONObject().put("target","original note").put("text","new note"))
                check(f.body().contains("${start}new note$end"))
                record("plain-note-exact-$index","CO07",exact)
                val part=f.call(JSONObject().put("target","new").put("text","changed"))
                check(f.body().contains("${start}changed note$end"))
                record("plain-note-substring-$index","CO07",part)
                val noted=f.entries().single { it.getBoolean("privacyContainer") }.getString("ref")
                val byRef=f.call(JSONObject().put("ref",noted).put("old","note").put("text","memo"))
                check(f.body().contains("${start}changed memo$end"))
                record("plain-note-ref-$index","CO07",byRef)
            }

            val image="<img data-attachment='media:${f.media.first().id.value}' alt='original'>"
            f.reset("<p>before</p>$image<p>after</p>")
            val inserted=f.call(JSONObject().put("text","inserted").put("at",JSONObject().put("after",f.ref("img"))))
            check(f.body().contains("$image<p>inserted</p>"))
            record("bare-image-anchor","CO08",inserted)
            val first=f.entries().first().getString("ref")
            val moved=f.call(JSONObject().put("action","block.move").put("ref",f.ref("img")).put("at",JSONObject().put("before",first)))
            check(f.body().contains("<body>$image<p>before</p>"))
            check(f.cards.openOriginal(f.media.first().id).use { it.readBytes() }.contentEquals(byteArrayOf(1,2,3)))
            record("bare-image-move","CO08",moved)
            output.parentFile.mkdirs()
            output.writeText(JSONObject().put("schema",1).put("contract","card-component-operations").put("scenarios",scenarios).toString(2))
            println("PASS registered CARD privacy, media ownership, legacy notes, stale refs and bare-image operations")
        } finally { root.deleteRecursively() }
    }

    private class Fixture(root:File) {
        val cards=testCards(File(root,"library"))
        private val title="Allowed/Card"
        val id=cards.create(title,"initial").value
        val media=listOf("image/png","audio/wav","video/mp4").mapIndexed { index,type ->
            cards.attach(id,"sample-$index."+listOf("png","wav","mp4")[index],type,byteArrayOf(1,2,3).inputStream())
        }
        var grant=WorkspaceGrant(card=setOf("read","edit","export","deliver"),cardNames=setOf(title))
        private val settings=AppSettings(agentDirectories=listOf(AgentDirectory(root.path,true,projectId="personal")))
        private val policy=WorkspaceCardPolicy("personal",root,{settings},CardSources(File(root,"mounts")),emptyList()) { grant }
        val catalog=WorkspaceTools({grant}) {}
        private val tool=CardTool(cards,CardFiles(cards,File(root,"exports")),settings,libraryRoot=root)
        private val registry:ToolRegistry
        init {
            reset("<p>public</p><a href='https://example.test'>link</a>")
            tool.managed(policy).register(catalog,tool,{UUID.randomUUID().toString()},{_,_->},{_,_->})
            registry=ToolRegistry(catalog.tools)
            // Serialize the actual model declaration too: Array fields must declare item types.
            check(catalog.tools.single().spec.toJson().toString().contains("components"))
        }
        fun call(op:JSONObject)=registry.executeWithOutcome("card",JSONObject().put("card",id).put("do",op).toString())
        fun entries():List<JSONObject> {
            val result=call(JSONObject().put("blocks",true))
            check(result.status==ToolExecution.Status.SUCCEEDED) { result.text }
            val rows=JSONObject(result.text).getJSONArray("blocks")
            return List(rows.length(),rows::getJSONObject)
        }
        fun ref(tag:String)=entries().single { it.getString("tag")==tag }.getString("ref")
        fun body()=requireNotNull(cards.document(id))
        fun reset(body:String) { check(cards.save(id,"<!doctype html><html><body>$body</body></html>")) }
    }
}
