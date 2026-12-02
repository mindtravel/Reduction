package com.mindtravel.reduction.feature.chat.model.tools

import com.mindtravel.reduction.runtime.execution.StaffExecutionReceipt
import com.mindtravel.reduction.model.adapters.DeepSeekHttp
import com.mindtravel.reduction.tests.model.DeepSeekLiveCredential
import com.mindtravel.reduction.model.chat.ChatMessage
import com.mindtravel.reduction.runtime.chat.model.ChatRequest
import com.mindtravel.reduction.model.chat.ChatStreamEvent
import com.mindtravel.reduction.model.routing.DeepSeekChatGateway
import com.mindtravel.reduction.model.chat.Role
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * The whole way back with the real model, run only when asked for: REDUCTION_PICTURE_STATUS
 * names a file holding what the launcher's `status` printed for a run that left a picture,
 * and the same live acceptance credential is used. The model is asked what the picture shows.
 */
class PictureReturnLiveTest {
    @Test
    fun theAssistantSeesThePictureAStaffLeft() {
        val status = System.getenv("REDUCTION_PICTURE_STATUS").orEmpty()
        assumeTrue(status.isNotEmpty())
        val key = DeepSeekLiveCredential.fromEnvironment()

        val progress = StaffExecutionReceipt.parse(File(status).readText())
        assertEquals(listOf("flag.png"), progress.images.map { it.name })
        val message = ChatMessage(
            Role.USER,
            "【任务 1 已结束】下面是它交回的结果。附图 1 张。这张图分成四格，按 左上、右上、左下、右下 的顺序说出每格的颜色，只答四个颜色词。",
            images = progress.images
        )
        val said = StringBuilder()
        DeepSeekChatGateway(DeepSeekHttp().withoutRedirects()).stream(
            ChatRequest(key, "deepseek-flash", listOf(message), emptyList(), temperature = 0.0)
        ) { event ->
            when (event) {
                is ChatStreamEvent.Content -> said.append(event.text)
                is ChatStreamEvent.Failure -> throw IllegalStateException(event.message)
                else -> Unit
            }
        }
        println("MODEL SAID: $said")
        val order = listOf("红", "绿", "蓝", "黄").map { said.indexOf(it) }
        assertTrue("the model did not name the four colours in order: $said", order.all { it >= 0 } && order == order.sorted())
    }
}
