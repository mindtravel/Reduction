package com.mindtravel.reduction.plugin.harness.legacy.node

import com.mindtravel.reduction.plugin.harness.shared.QuestionPresentation

import org.json.JSONObject
import org.junit.Test
import java.time.Instant

class QuestionPresentationTest {
    @Test fun retainsTheOriginalQuestionAndShowsOnlyRelevantContext() {
        fun item(question: String, title: String = "") = JSONObject().put("text",question).put("title",title)
        val chat = item("选哪一份？").put("subjectContext","请为十一月盘点选用财务报表。\nD:/private/report.xlsx")
        QuestionPresentation.chat(chat)
        check(chat.getString("event")=="请为十一月盘点选用财务报表。" && !chat.has("subjectContext"))
        check(chat.getString("decision")=="选哪一份？")
        val legacy = item("想精简哪几张卡片，或哪个文件夹里的卡片？")
        QuestionPresentation.chat(legacy)
        check(legacy.getString("event").contains("卡库") && legacy.getString("decision")==legacy.getString("text"))

        val ticket = JSONObject().put("summary","报销提醒没有设成。").put("result",
            "未设置当地时间（Asia/Shanghai）2026 年 11 月 24 日 20:00 的一次性提醒「请提交报销」。")
        val current = item("你想用哪个应用设置这条提醒？")
        QuestionPresentation.ticket(current,ticket,Instant.parse("2026-11-25T00:00:00Z"))
        check(current.getString("event").contains("没有设成，原定时间已过"))
        check(current.getString("decision").contains("新时间") && current.getString("text")=="你想用哪个应用设置这条提醒？")
        val before = item(current.getString("text"))
        QuestionPresentation.ticket(before,ticket,Instant.parse("2026-11-24T10:00:00Z"))
        check(before.getString("decision")==before.getString("text"))

        val summary = "已读回论文附件。当前只能读卡片，论文尚未附上。\nSHA-256 0123456789abcdef"
        val permission=item("可以开放卡片编辑权限吗？")
        QuestionPresentation.ticket(permission,JSONObject().put("summary",summary))
        check(permission.getString("event")=="已读回论文附件。当前只能读卡片，论文尚未附上。")
        check(permission.getString("decision")==permission.getString("text"))
        val scoped=item("能为这次操作开放个人卡库的写入权限吗？")
        QuestionPresentation.ticket(scoped,JSONObject().put("summary","原文已下载。个人卡库目前只读。")
            .put("handoff",JSONObject().put("acceptance","将已核验的《样本论文》v2 原文 PDF 附到对应卡片并核实可打开")))
        check(scoped.getString("decision")=="是否允许将已核验的《样本论文》v2 原文 PDF 附到对应卡片？")
        check("上次执行" in scoped.getString("event") && "目前只读" !in scoped.getString("event"))
        val edit=item("能开放《采购记录》这张卡片的编辑权限吗？")
        val details=JSONObject().put("summary","已检查采购记录。").put("result","《采购记录》中的“中间中间”可删去重复词，保留为“中间”。")
        QuestionPresentation.ticket(edit,details)
        check(edit.getString("decision")=="是否允许把《采购记录》里的“中间中间”改为“中间”？")
        details.put("result","《另一张卡》中的“中间中间”可删去重复词，保留为“中间”。")
        QuestionPresentation.ticket(edit,details)
        check(edit.getString("decision")==edit.getString("text"))
        val sensitive=item("需要哪份原件？").put("subjectContext","API_KEY=fixture-secret。\n已收到论文摘要。")
        QuestionPresentation.chat(sensitive)
        check("fixture-secret" !in sensitive.toString() && "论文摘要" in sensitive.getString("event"))
    }
}
