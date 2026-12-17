package com.mindtravel.reduction.plugin.harness.superagent.runtime

import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.PictureText
import com.mindtravel.reduction.runtime.api.model.ChatImage
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.Role
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PictureTextTest {
    private fun image(n: Int) = ChatImage("screen-$n.png", "image/png", "pic-$n")
    private fun picture(n: Int) = ChatMessage(Role.USER, "［程序补充］画面 $n", images = listOf(image(n)))

    @Test fun tenScreenshotsKeepOnlyRecentImagesAndReplaceOlderWithSummaries() {
        val stored = (0 until 10).flatMap { listOf(picture(it), ChatMessage(Role.ASSISTANT, "看到 $it")) }
        val before = stored.map { it.toJson().toString() }
        val text = PictureText(summary = { image -> "概括-${image.name}" })
        val sent = text.shorten(stored)
        val images = sent.sumOf { it.images.size }
        assertTrue("以图片形式出现的截图不超过 6 张，实际 $images", images <= 6)
        assertTrue("较早的画面应换成概括文字", sent.any { it.content!!.endsWith("较早的画面（已省略图片）：概括-screen-0.png") })
        assertTrue("较早的消息不带图", sent.first { it.content!!.endsWith("较早的画面（已省略图片）：概括-screen-0.png") }.images.isEmpty())
        assertEquals("存储历史不变", before, stored.map { it.toJson().toString() })
    }

    @Test fun aPersonsWordsStayWhenTheirOldPicturesBecomeText() {
        val said = ChatMessage(Role.USER, "帮我看看这张表哪里错了", images = listOf(image(100)))
        val tool = ChatMessage(Role.TOOL, "window_id=1", toolCallId = "c1", images = listOf(image(101)))
        val stored = listOf(said, tool) + (0 until 7).map { picture(it) }
        val sent = PictureText(summary = { "一张表" }).shorten(stored)
        assertEquals("帮我看看这张表哪里错了\n较早的画面（已省略图片）：一张表", sent[0].content)
        assertTrue(sent[0].images.isEmpty())
        assertEquals("a tool result keeps its text and call id", "window_id=1" to "c1", sent[1].content to sent[1].toolCallId)
        assertTrue(sent[1].images.isEmpty())
        assertEquals(3, sent.sumOf { it.images.size })
    }

    @Test fun aCutWaitsUntilTheHighMarkAndThenDropsToOneLowWindow() {
        val text = PictureText(summary = { image -> "s-${image.name}" })
        val history = (0 until 7).map { picture(it) }.toMutableList()
        // 6 screenshots are sent as images; the 7th brings it over the high mark and cuts to 3.
        val atSix = text.shorten(history.take(6))
        assertEquals(6, atSix.sumOf { it.images.size })
        val atSeven = text.shorten(history)
        assertEquals(3, atSeven.sumOf { it.images.size })
        assertTrue(atSeven.take(4).all { it.images.isEmpty() && it.content!!.contains("较早的画面（已省略图片）：") })
        assertTrue(atSeven.drop(4).all { it.images.isNotEmpty() })
    }

    @Test fun theRequestPrefixIsByteStableBetweenCuts() {
        val text = PictureText(summary = { image -> "s-${image.name}" })
        val history = (0 until 7).map { picture(it) }.toMutableList()
        val first = text.shorten(history).map { it.toJson().toString() }
        val requests = mutableListOf<List<String>>()
        for (n in 7..9) {
            history += picture(n)
            val rendered = text.shorten(history).map { it.toJson().toString() }
            requests += rendered
        }
        // Three consecutive requests after one cut keep the earlier messages byte-for-byte.
        for (request in requests) assertTrue("previous request must stay a prefix", request.take(first.size) == first)
        assertTrue(requests[0] == requests[1].take(requests[0].size))
        assertTrue(requests[1] == requests[2].take(requests[1].size))
        assertTrue(requests.all { list -> list.count { message -> message.contains("data:image") } <= 6 })
    }

    @Test fun aLateSummaryOnlyAppearsAtTheNextCutNotBetweenCuts() {
        val summaries = mutableMapOf<String, String>()
        val text = PictureText(summary = { image -> summaries[image.name] })
        val history = (0 until 7).map { picture(it) }.toMutableList()
        val cut = text.shorten(history)
        assertTrue(cut.first().content!!.endsWith("较早的画面（已省略图片）"))
        // The summary arrives after the cut: the request prefix must not change yet.
        summaries["screen-0.png"] = "微信聊天窗口"
        history += picture(7)
        history += picture(8)
        history += picture(9)
        val between = text.shorten(history)
        assertTrue(between.first().content!!.endsWith("较早的画面（已省略图片）"))
        // The next cut refreshes omitted screenshots with the ready summary.
        history += picture(10)
        val nextCut = text.shorten(history)
        assertTrue(nextCut.first().content!!.endsWith("较早的画面（已省略图片）：微信聊天窗口"))
    }

    @Test fun aFailedOrBlankSummaryFallsBackToThePlaceholder() {
        val text = PictureText(summary = { image -> if (image.name == "screen-0.png") "  " else null })
        val history = (0 until 7).map { picture(it) }
        val cut = text.shorten(history)
        assertTrue(cut.take(4).all { it.content!!.endsWith("较早的画面（已省略图片）") })
        assertFalse(cut.any { it.images.isNotEmpty() && it.content!!.endsWith("较早的画面（已省略图片）") })
    }
}
