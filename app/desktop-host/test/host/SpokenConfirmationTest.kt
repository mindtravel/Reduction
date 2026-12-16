package com.mindtravel.reduction.app.desktophost.host

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SpokenConfirmationTest {
    @Test fun aShortPlainReplyAnswersTheQuestion() {
        for (reply in listOf("发", "发吧。", "好的", "可以！", " 嗯 ", "OK", "继续", "行啊", "是的")) {
            assertEquals(reply, true, SpokenConfirmation.decision(reply))
        }
        for (reply in listOf("不", "别发", "等等", "等一下。", "取消", "算了吧", "先别发", "不用了", "no")) {
            assertEquals(reply, false, SpokenConfirmation.decision(reply))
        }
    }

    @Test fun anythingElseStaysAnOrdinaryMessage() {
        for (reply in listOf("", "发给我妈之前先把称呼改成爸妈", "好的那你顺便把昨天的会议纪要也整理一下发我", "今天天气不错",
            "发什么", "可以改一下吗", "不发的话会怎样")) {
            assertNull(reply, SpokenConfirmation.decision(reply))
        }
    }

    @Test fun theQuestionSaysWhatCannotBeUndoneAndWhatWouldBeSent() {
        val request = McpApprovalRequest("confirm-1", "确认执行不可逆的工具", "…", null, "当前对话", "cua_type_text",
            "向窗口或控件输入文字。动作后用 get_window_state 读回文字并核对。", "pid", "42", commits = true,
            irreversible = true, content = "爸妈晚上好")
        val question = SpokenConfirmation.question(request)
        assertTrue(question, question.contains("收不回来"))
        assertTrue("it says how to stop it", question.contains("等等"))
        assertTrue(question, question.contains("向窗口或控件输入文字"))
        assertTrue(question, question.contains("爸妈晚上好"))
        assertTrue(question, !question.contains("get_window_state"))
    }
}
