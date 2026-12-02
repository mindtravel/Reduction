package com.mindtravel.reduction.checks.desktopwindows.legacy.node

import com.mindtravel.reduction.plugin.harness.shared.QuestionStore
import com.mindtravel.reduction.plugin.harness.legacy.node.tasks.WorkOrders

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WorkOrdersTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun acceptedAnswerRetainsItsPendingHandoffAndOriginalGrant() {
        val file = temporary.root.resolve("orders.sqlite3")
        val db = com.mindtravel.reduction.app.desktophost.host.WorkOrders(file)
        val grant = QuestionStore.AnswerBinding("study", "workspace-scope", "phone/grant")
        val delivery = QuestionStore.AnswerDelivery("version", grant, "private routing", "采用甲")
        val answer = JSONArray(listOf("study", "order", "input", delivery.note)).toString()
        db.markAnswered(delivery.version, answer, "选哪份？", "选哪份？", delivery)
        val reopened = com.mindtravel.reduction.app.desktophost.host.WorkOrders(file)
        assertEquals(answer, reopened.answer(delivery.version))
        assertEquals(listOf(delivery), reopened.pendingDeliveries())
        repeat(2) { reopened.finishDelivery(delivery.version) }
        assertTrue(com.mindtravel.reduction.app.desktophost.host.WorkOrders(file).pendingDeliveries().isEmpty())
        assertEquals(grant, reopened.answerBinding(delivery.version))
    }

    @Test fun questionsRetainTheirScopeAndAnswerAcrossReopen() {
        val file = temporary.root.resolve("orders.sqlite3")
        val original = com.mindtravel.reduction.app.desktophost.host.WorkOrders(file)
        val choices = JSONArray(listOf("甲", "乙"))
        original.saveQuestion("current", "study", "/current", "请选择原件", choices, "chief", "")
        original.saveQuestion("current", "study", "/current", "请选择原件", choices, "chief", "核对参考资料。")
        original.saveQuestion("current", "study", "/current", "请选择原件", choices, "chief", "不要覆盖原始上文。")
        original.saveQuestion("other", "study", "/previous", "请选择旧原件", choices, "chief", "")

        val reopened = com.mindtravel.reduction.app.desktophost.host.WorkOrders(file)
        assertEquals(original.origin, reopened.origin)
        val question = reopened.pendingQuestions("study", "/current").single()
        assertEquals("current", question.getString("version"))
        assertEquals("核对参考资料。", question.getString("subjectContext"))
        reopened.markAnswered("current", "甲", question.getString("text"), question.getString("text"))

        val afterAnswer = com.mindtravel.reduction.app.desktophost.host.WorkOrders(file)
        assertEquals("甲", afterAnswer.answer("current"))
        assertTrue(afterAnswer.pendingQuestions("study", "/current").isEmpty())
        assertEquals("other", afterAnswer.pendingQuestions("study", "/previous").single().getString("version"))
    }
}
