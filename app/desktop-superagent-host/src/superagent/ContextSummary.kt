package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.SummaryCard
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.SummaryCardStore
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.SummaryModel
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.card.CardWriteTarget
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.api.model.ToolRequirement
import com.mindtravel.reduction.runtime.lifecycle.loop.ModelResponseCollector
import org.jsoup.Jsoup
import org.jsoup.nodes.TextNode
import org.json.JSONObject

/** Summary cards live in the user's normal card library through the normal versioned write path. */
class CardRepositorySummaryCards(private val cards: CardRepository) : SummaryCardStore {
    /** Test seam: runs after the version snapshot is read and before the write is submitted. */
    internal var beforeSubmit: ((Int) -> Unit)? = null

    override fun read(cardId: String?, path: String): SummaryCard? {
        val row = if (cardId != null) cards.readSnapshot(cardId)
        else cards.resolve(path)?.let { card -> cards.readSnapshot(card.id.value) }
        if (row == null) return null
        return SummaryCard(row.info.id, plain(row.text))
    }

    override fun write(cardId: String?, path: String, text: String): SummaryCard {
        var knownId = cardId
        val document = document(text)
        repeat(MAX_ATTEMPTS) {
            val currentId = knownId
            val target = runCatching {
                if (currentId != null) {
                    val snapshot = cards.cardEditorSnapshot(currentId)
                    if (snapshot.isNotBlank()) {
                        val row = JSONObject(snapshot)
                        CardWriteTarget(row.getString("scope"), currentId, row.getString("path"),
                            row.getString("revision"), null)
                    } else null
                } else null
            }.getOrNull() ?: CardWriteTarget(
                cards.cardWriteScope(), null, path, null, null
            )
            beforeSubmit?.invoke(it)
            val receipt = JSONObject(cards.submitCardWrite(target.request(document)))
            when (val status = receipt.optString("status")) {
                "created", "saved" -> {
                    val storedId = receipt.getString("cardId")
                    val stored = read(storedId, path)
                    return stored ?: SummaryCard(storedId, text.trim())
                }
                "not_found" -> knownId = null
                "path_conflict" -> {
                    val existing = runCatching { cards.resolve(path) }.getOrNull()
                    knownId = existing?.id?.value ?: throw IllegalStateException("摘要卡片路径已被占用：$path")
                }
                "version_conflict", "scope_changed" -> Unit
                else -> throw IllegalStateException("无法保存摘要卡片：$status")
            }
        }
        throw IllegalStateException("无法保存摘要卡片：多次版本冲突")
    }

    companion object {
        private const val MAX_ATTEMPTS = 5

        internal fun document(text: String): String {
            val escaped = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\r\n", "\n").replace("\r", "\n")
            val body = escaped.split("\n").joinToString("<br>")
            return "<!doctype html>\n<html><head></head><body><p>$body</p></body></html>"
        }

        internal fun plain(document: String): String {
            val start = document.trimStart()
            if (!start.startsWith("<!doctype html", ignoreCase = true) && !start.startsWith("<html", ignoreCase = true))
                return document.trim()
            val body = Jsoup.parse(document).body()
            body.select("script,style,template,noscript").remove()
            body.select("br").forEach { it.replaceWith(TextNode("\n")) }
            for (block in body.select("p,div,li,h1,h2,h3,h4,h5,h6,pre,blockquote,tr")) block.appendText("\n")
            return body.wholeText().trim()
        }
    }
}

/** One summary call on a session role's configured model, without tools. */
class RoleSummaryModel(private val open: () -> ModelSession) : SummaryModel {
    override fun summarize(messages: List<ChatMessage>, cancellation: CancelSignal): String {
        val session = open()
        try {
            val response = ModelResponseCollector.collect(session, ModelInput(
                messages = messages,
                tools = emptyList(),
                temperature = 0.2,
                requirement = ToolRequirement.NONE,
                cancellation = cancellation
            ))
            return response.content
        } finally {
            runCatching { session.close() }
        }
    }
}
