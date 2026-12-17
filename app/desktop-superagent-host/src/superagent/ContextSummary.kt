package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.ConversationSummary
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.SummaryCard
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.SummaryCardChanged
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.SummaryCardPathConflict
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.SummaryCardRead
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.SummaryCardStore
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.SummaryModel
import com.mindtravel.reduction.runtime.config.AppSettings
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
import java.util.UUID

/** Summary cards live in the user's normal card library through the normal versioned write path. */
class CardRepositorySummaryCards(private val cards: CardRepository) : SummaryCardStore {
    /** Test seam: runs after the version snapshot is read and before the write is submitted. */
    internal var beforeSubmit: ((Int) -> Unit)? = null

    override fun read(cardId: String): SummaryCardRead = try {
        val row = cards.readSnapshot(cardId)
        if (row == null) SummaryCardRead.Missing
        else SummaryCardRead.Found(SummaryCard(row.info.id, plain(row.text), row.revision))
    } catch (failure: Throwable) {
        SummaryCardRead.Failed(failure.message.orEmpty())
    }

    override fun write(
        cardId: String?, path: String, text: String,
        operationId: String?, expectedRevision: String?
    ): SummaryCard {
        var knownId = cardId
        val document = document(text)
        val baseOperation = operationId ?: UUID.randomUUID().toString()
        repeat(MAX_ATTEMPTS) { attempt ->
            val currentId = knownId
            val operation = attemptOperation(baseOperation, attempt)
            val target = runCatching {
                if (currentId != null) {
                    val snapshot = cards.cardEditorSnapshot(currentId)
                    if (snapshot.isNotBlank()) {
                        val row = JSONObject(snapshot)
                        CardWriteTarget(row.getString("scope"), currentId, row.getString("path"),
                            expectedRevision ?: row.getString("revision"), null, operation)
                    } else null
                } else null
            }.getOrNull()
            if (target == null && expectedRevision != null) throw SummaryCardChanged()
            val actual = target ?: CardWriteTarget(
                cards.cardWriteScope(), null, path, null, null, operation
            )
            beforeSubmit?.invoke(attempt)
            val receipt = JSONObject(cards.submitCardWrite(actual.request(document)))
            when (val status = receipt.optString("status")) {
                "created", "saved" -> {
                    val storedId = receipt.getString("cardId")
                    val stored = (read(storedId) as? SummaryCardRead.Found)?.card
                    return stored ?: SummaryCard(storedId, text.trim(), receipt.optString("revision").ifBlank { null })
                }
                "not_found" -> {
                    if (expectedRevision != null) throw SummaryCardChanged()
                    knownId = null
                }
                "path_conflict" -> throw SummaryCardPathConflict(path)
                "version_conflict" -> if (expectedRevision != null) throw SummaryCardChanged()
                "scope_changed" -> Unit
                else -> throw IllegalStateException("无法保存摘要卡片：$status")
            }
        }
        throw IllegalStateException("无法保存摘要卡片：多次版本冲突")
    }

    companion object {
        private const val MAX_ATTEMPTS = 5

        /** Retries of one write keep deterministic operation ids so a crash replay returns the same card. */
        private fun attemptOperation(base: String, attempt: Int): String =
            if (attempt == 0) base
            else UUID.nameUUIDFromBytes("$base:$attempt".toByteArray(Charsets.UTF_8)).toString()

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

/** Summary hooks the desktop host exposes from the person's settings; null ports keep the plain cut. */
class DesktopSummarySettings(
    private val settings: () -> AppSettings,
    private val cards: SummaryCardStore?
) {
    fun model(open: () -> ModelSession): SummaryModel? =
        if (settings().summaryBeforeCut) RoleSummaryModel(open) else null

    fun cards(): SummaryCardStore? =
        if (settings().summaryBeforeCut) cards else null

    fun folder(): String = settings().summaryFolder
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
