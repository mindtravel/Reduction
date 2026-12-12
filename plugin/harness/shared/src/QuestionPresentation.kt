package com.mindtravel.reduction.plugin.harness.shared

import org.json.JSONObject
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

/** Uses concise user-facing statements from the exact question or delivery, never evidence notes or tool output. */
object QuestionPresentation {
    private val privateText = Regex("""https?://|\b[a-fA-F0-9]{8}(?:-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}\b|\b[a-fA-F0-9]{16,}\b|\b[A-Z]-\d{2}\b|\b(?:orchestrator|order|workspace|task|node)/|[A-Za-z]:[/\\]|/(?:home|mnt|tmp|Users)/|(?:SHA-?256|HTTP \d{3}|ARTIFACT|StackTrace)""",RegexOption.IGNORE_CASE)
    private val linkLabel = Regex("""\[([^\]\n]+)\]\([^\n)]*\)""")
    private val credential = Regex("""(?i)(?:password|credential|access[_ -]?token|api[_ -]?key|authorization|密码|密钥)\s*[:=：]|bearer\s+\S+|(?:sk-|ghp_)[a-z0-9_-]{12,}""")
    private val sectionOrList = Regex("""^(?:#{1,6}\s|[-*>]\s|\d+[.)]\s|\|)""")
    private val sentences = Regex("""(?<=[。！？!?])\s*|\n+""")
    private val meta = Regex("""^(?:[\d:]+ 冻结快照|验收条件|交付目标|请查阅|结论与证据|执行分工未完成|完成交付未完成|已保留 \d+ 项执行结果|最终验收由用户决定|整单验收待定)""")

    private fun plain(text: String) = linkLabel.replace(text.substringBefore("【详情】").substringBefore("\u0060\u0060\u0060")) { it.groupValues[1] }.replace("**","").trim()
    private fun presentable(text: String) = !privateText.containsMatchIn(text) && !credential.containsMatchIn(text) && text.none(Char::isISOControl)

    private fun facts(text: String, limit: Int = 2): List<String> = sentences.split(plain(text))
        .asSequence().map(String::trim).filter { it.length in 3..115 && presentable(it) &&
            !sectionOrList.containsMatchIn(it) && !meta.containsMatchIn(it) && it.last() !in "？?" }
        .take(limit).toList()

    private fun fact(text: String) = facts(text,1).firstOrNull()?.takeUnless {
        it.trimEnd('。','！','!','.') in setOf("可以","好的","同意","是的","继续","OK","Yes")
    }.orEmpty()
    private fun statement(text: String) = text.trimEnd('。','！','!','？','?',' ').let { if(it.isBlank()) "" else "$it。" }
    private fun question(text: String) = plain(text).replace(Regex("""\b[A-Z]-\d{2}\s*"""), "")
        .takeIf { it.length in 2..150 && presentable(it) }.orEmpty()

    fun origin(text: String): String =
        fact(text).ifBlank { question(text).takeIf { it.endsWith('？') || it.endsWith('?') }.orEmpty() }

    fun independentReviewPending(acceptance: String, summary: String, ticket: JSONObject): Boolean =
        acceptance.isNotBlank() && ticket.optJSONObject("workOrder")?.optString("acceptance")==acceptance &&
            ("独立审核人" in acceptance || "独立人工审核" in acceptance) &&
            ("未审核不计为验收通过" in acceptance || "须由独立" in acceptance) &&
            Regex("""(?:^|[。！？\n])\s*独立(?:人工)?审核(?:尚|仍)?待(?:签署|签核|签字)(?:[，,]\s*整单验收待定)?[。.]?\s*$""").containsMatchIn(summary)

    fun chat(item: JSONObject) {
        val canonical = item.getString("text")
        val source = origin(item.optString("subjectContext"))
        val situation = when {
            source.isNotBlank() -> source.takeIf { it.last() in "？?" } ?: statement(source)
            Regex("""(?:精简|缩减).{0,20}(?:卡片|文件夹)""").containsMatchIn(canonical) -> "你想精简个人卡库里的内容，范围还没指定。"
            else -> ""
        }
        item.remove("subjectContext")
        item.put("event",situation).put("decision",question(canonical).ifBlank { "你可以补充下面这项信息吗？" })
        if (source.isNotBlank()) item.put("sourceText",source)
    }

    fun ticket(item: JSONObject, ticket: JSONObject, now: Instant = Instant.now()) {
        val canonical = item.getString("text")
        val summary = ticket.optString("summary")
        val handoff = ticket.optJSONObject("handoff")
        val request = fact(handoff?.optString("intentQuote").orEmpty()).ifBlank {
            fact(handoff?.optString("acceptance").orEmpty())
        }.ifBlank { fact(ticket.optString("goal")) }
        // A workspace agent explicitly waiting on the user stores its report summary in error. Other
        // error fields contain runtime diagnostics and do not supply a business description.
        val blocked = if(ticket.optString("phase")=="等用户决定") facts(ticket.optString("error")) else emptyList()
        val lead = facts(summary).ifEmpty { blocked }.ifEmpty {
            facts(ticket.optJSONObject("handoff")?.optString("acceptance").orEmpty(),1)
        }.ifEmpty { facts(ticket.optString("goal"),1) }
        val reminder = if ("提醒" in canonical && ("设" in canonical || "改期" in canonical))
            expiredReminder(ticket.optString("result"),today=now) else null
        val situation = when {
            reminder != null -> "「${reminder.second}」提醒原定 ${reminder.first}，没有设成，原定时间已过。"
            else -> lead.joinToString("") { statement(it.replace("目前只读","在上次执行时只读")) }
        }
        val permission = Regex("""^(?:能否|能|可以)?为(?:这次|本次)操作开放(.{1,32}?写入权限)吗[？?]$""").matchEntire(canonical)
        val action = fact(ticket.optJSONObject("handoff")?.optString("acceptance").orEmpty())
            .trimEnd('。').substringBefore("并核实")
        val edit = if ("编辑权限" in canonical) Regex("""《([^《》\n]{1,36})》中的“([^“”\n]{1,36})”[^。！？\n]{0,36}?(?:保留为|改为)“([^“”\n]{1,36})”""")
            .find(ticket.optString("result"))?.groupValues?.takeIf {
                canonical.contains("《${it[1]}》") && it.drop(1).all(::presentable)
            } else null
        val decision = when {
            reminder != null -> "还需要设置这条提醒吗？如需要，请给一个新时间。"
            edit != null -> "是否允许把《${edit[1]}》里的“${edit[2]}”改为“${edit[3]}”？"
            permission!=null && action.startsWith("将") && action.length<=64 && presentable(permission.groupValues[1]) ->
                "是否允许${action}？"
            else -> question(canonical).ifBlank { "你可以补充这项工作缺少的信息吗？" }
        }
        item.put("event",situation).put("decision",decision)
        if (request.isNotBlank()) item.put("sourceText",statement(request))
    }

    private fun expiredReminder(result: String, today: Instant): Pair<String,String>? {
        val record=Regex("""(?m)^未设置当地时间（([^）\n]{1,60})）(\d{4}) 年 (\d{1,2}) 月 (\d{1,2}) 日 (\d{1,2}):(\d{2}) 的一次性提醒「([^」\n]{3,80})」[。.]?$""")
            .find(result)?.groupValues ?: return null
        val (zone,year,month,day,hour) = record.drop(1)
        val time=runCatching {
            LocalDateTime.of(year.toInt(),month.toInt(),day.toInt(),hour.toInt(),record[6].toInt())
                .atZone(ZoneId.of(zone)).toInstant()
        }.getOrNull() ?: return null
        val label=plain(record[7]).removePrefix("请")
        if (time>=today || !presentable(label)) return null
        return "${month} 月 ${day} 日 ${hour}:${record[6]}" to label
    }

    fun review(item: JSONObject, delivery: JSONObject, ticket: JSONObject, acceptance: String) {
        val summary=delivery.getString("summary")
        val blocked=independentReviewPending(acceptance,summary,ticket)
        val subject=question(ticket.optString("reviewSubject")).ifBlank { fact(item.getString("title")) }.replace("整单报告","报告")
        val highlights=facts(summary).map { it.removePrefix("完整文字报告已交付，") }
        val situation=if(blocked) {
            val automated=Regex("""(?:通过本地自动门禁|自动检查(?:已)?通过)""").containsMatchIn(summary)
            val title=subject.takeIf(String::isNotBlank)?.let { "《$it》已交付。" }.orEmpty()
            title + (if(automated) "自动检查已通过，" else "")+"这版报告尚缺独立审核人的签署结论。"
        } else {
            val title=subject.takeIf(String::isNotBlank)?.let { "《$it》已交付。" }.orEmpty()
            title + highlights.filterNot { it.startsWith("完整文字报告已交付") || "最终验收由用户决定" in it || it in title }
                .firstOrNull()?.let(::statement).orEmpty()
        }
        val criteria=fact(acceptance).trimEnd('。')
        val decision=when {
            blocked -> "能请独立审核人补交签署结论吗？"
            criteria.isNotBlank() -> "$criteria。报告符合这些要求吗？"
            subject.isNotBlank() -> "这份报告是否符合要求，可以验收？"
            else -> question(item.getString("text")).ifBlank { "这项交付是否符合要求？" }
        }
        item.put("event",situation.ifBlank { "整单报告已交付，正在等待验收。" })
            .put("decision",decision).put("reviewAvailable",!blocked)
        if (criteria.isNotBlank()) item.put("sourceText",statement(criteria))
    }
}
