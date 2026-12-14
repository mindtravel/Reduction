package com.mindtravel.reduction.plugin.standard.cards

import org.jsoup.Jsoup
import com.mindtravel.reduction.runtime.api.prompt.PromptCardSources
import com.mindtravel.reduction.runtime.api.prompt.PromptKind

/** Prompt cards are edited by the user. Read them at request time, after ordinary autosave or device sync. */
object WorkflowPromptCards {
    fun bind(cards:CardRepository, sources:PromptCardSources) {
        sources.bindCards { resource ->
            val name = when(resource.kind) {
                PromptKind.WORKFLOW -> "提示词/工作流/" + resource.id.removePrefix("workflow/")
                PromptKind.SKILL -> "提示词/技能/" + resource.id.removePrefix("skill/")
                PromptKind.TEXT -> "提示词/Harness/" + resource.id
            }
            if (cards.isProgramCard(name)) return@bindCards cards.read(name)?.let(::decode)
                ?.takeUnless { sources.isRetiredDefault(resource, it) }
            val candidates = cards.store.findByTitle(name.substringAfterLast('/')).filter { it.path == name }
                .map { it.id to decode(it.document) }
                .filterNot { (_, text) -> sources.isRetiredDefault(resource, text) }
            val variants = candidates.map { it.second }.distinctBy {
                if (resource.kind == PromptKind.WORKFLOW) it.replace("\r\n","\n").trim() else it
            }
            require(variants.size <= 1) {
                "工作流提示词「$name」有多个不同的自定义版本，请在卡片目录保留一个正式名称，其他版本可改名：" +
                    candidates.joinToString("、") { it.first.value }
            }
            // The research workflow historically consumed the entire skill source, with card-edge whitespace removed.
            variants.singleOrNull()?.let { if (resource.kind == PromptKind.SKILL && resource.configPath != null) it.trim() else it }
        }
    }

    fun decode(raw:String):String {
        val start=raw.trimStart()
        if(!start.startsWith("<!doctype html",ignoreCase=true) && !start.startsWith("<html",ignoreCase=true))return raw
        val body=Jsoup.parse(raw).body()
        body.select("script,style,template,noscript").remove()
        val child=body.children().singleOrNull()
        if(child?.tagName()=="pre")return child.wholeText()
        for(block in body.select("p,div,li,h1,h2,h3,h4,h5,h6,pre,blockquote,tr"))block.appendText("\n")
        return body.wholeText().trimEnd() + "\n"
    }

    /** The user owns the formal prompt cards; an agent may only add a new draft under 提示词/草稿. */
    enum class Writer { USER, AGENT }

    fun requireEditable(name:String,writer:Writer,creatingDraft:Boolean=false) {
        if (writer == Writer.USER) return
        requireAgentEditable(name,creatingDraft)
    }

    fun requireAgentEditable(name:String,creatingDraft:Boolean=false) {
        val clean=CardRepository.cleanName(name) ?: return
        require(!clean.startsWith("提示词/") || (creatingDraft && clean.startsWith("提示词/草稿/"))) {
            "正式提示词由用户直接调整；请把建议另存到提示词/草稿。"
        }
    }
}
