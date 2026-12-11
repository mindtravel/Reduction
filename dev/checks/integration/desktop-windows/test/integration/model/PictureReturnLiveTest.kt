package com.mindtravel.reduction.checks.desktopwindows.integration.model

import com.mindtravel.reduction.runtime.api.workflow.WorkerExecutionReceipt
import com.mindtravel.reduction.runtime.http.ModelHttp
import com.mindtravel.reduction.runtime.api.settings.ModelPlugins
import com.mindtravel.reduction.checks.desktopwindows.integration.workflow.DeepSeekLiveCredential
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.plugin.model.support.CompletionsGateway
import com.mindtravel.reduction.runtime.api.model.Role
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
    fun theAssistantSeesThePictureAWorkerLeft() {
        val status = System.getenv("REDUCTION_PICTURE_STATUS").orEmpty()
        assumeTrue(status.isNotEmpty())
        val key = DeepSeekLiveCredential.fromEnvironment()

        val progress = WorkerExecutionReceipt.parse(File(status).readText())
        assertEquals(listOf("flag.png"), progress.images.map { it.name })
        val message = ChatMessage(
            Role.USER,
            "【任务 1 已结束】下面是它交回的结果。附图 1 张。这张图分成四格，按 左上、右上、左下、右下 的顺序说出每格的颜色，只答四个颜色词。",
            images = progress.images
        )
        val said = StringBuilder()
        val base = ModelPlugins.defaultBase("deepseek")
        CompletionsGateway(ModelHttp(baseUrl = base).withoutRedirects()).stream(
            ChatRequest(key, "deepseek-flash", listOf(message), emptyList(), temperature = 0.0,
                modelPlugin = "deepseek")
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
