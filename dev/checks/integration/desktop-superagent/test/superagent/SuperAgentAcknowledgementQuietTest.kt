package com.mindtravel.reduction.checks.desktopsuperagent.superagent

import com.mindtravel.reduction.app.desktopsuperagent.superagent.SuperAgentConversationDelivery
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.TimeUnit

/** LC14: the engine's acceptance acknowledgement is recorded as sent, never shown. */
class SuperAgentAcknowledgementQuietTest {
    @get:Rule val folder=TemporaryFolder()

    @Test fun lc14AnAcceptedHandOverIsRecordedAsSentButNotShownOrSpoken():Unit=fixture("lc14").use { h->
        val assistantWords="好的，我把刚才讨论的内容整理成一张卡片。"
        val origin=h.original(SuperAgentConversationDelivery.DESKTOP,text="把刚才讨论的内容整理成一张卡片")
        // The assistant's own reply is already in the conversation when the engine's
        // acceptance acknowledgement arrives.
        assertTrue(h.desktop.conversation.acceptWorkspaceDelivery("assistant-own-words","origin",1000L,assistantWords,announce=false))
        val before=h.desktop.rows().length()

        val acknowledgement=origin.copy(id="core-acknowledgement",kind="acknowledgement",text=assistantWords)
        h.publish(acknowledgement)
        h.outbox.sent().get(5,TimeUnit.SECONDS)

        assertEquals("the engine sees the acknowledgement as sent", "sent", h.core.receipts.get("core-acknowledgement")!!.status)
        assertEquals("an acknowledgement is not put into the conversation", before, h.desktop.rows().length())
        assertTrue("an acknowledgement is not spoken", h.desktop.announcements.isEmpty())
        assertEquals(0, h.bridge.pending(SuperAgentConversationDelivery.DESKTOP).length())
        assertEquals(0, h.bridge.pending(DeliveryFixture.PHONE).length())
        val facts=requireNotNull(h.bridge.facts(SuperAgentConversationDelivery.DESKTOP, h.bridge.deliveryId("core-acknowledgement")))
        assertFalse(facts.getBoolean("offered"))
        assertFalse(facts.getBoolean("historySaved"))

        // The later result still reaches the conversation, after the assistant's own reply.
        val result=origin.copy(id="core-result",kind="reply",text="卡片已写好，入口在这里。")
        h.stage(result)
        assertEquals(1, h.bridge.deliverDesktop())
        val rows=h.desktop.rows()
        val replyIndex=indexOf(rows,assistantWords)
        val resultIndex=indexOf(rows,"卡片已写好，入口在这里。")
        assertTrue("the assistant's own reply is in the conversation", replyIndex>=0)
        assertTrue("the result follows the assistant's own reply", resultIndex>replyIndex)
        assertEquals("the acknowledgement text appears once, not twice", 1, count(rows,assistantWords))
        assertEquals(1, h.desktop.announcements.size)
        assertTrue(h.desktop.announcements.single().second.contains("卡片已写好"))
    }

    @Test fun lc14ARefusedRequestIsStillDelivered():Unit=fixture("lc14-refusal").use { h->
        val refusal=h.original(SuperAgentConversationDelivery.DESKTOP,text="未受理：需求里没有写清楚要做什么")
            .copy(id="core-refusal",kind="declined")
        h.stage(refusal)
        assertEquals(1, h.bridge.deliverDesktop())
        assertEquals("sent", h.core.receipts.get("core-refusal")!!.status)
        assertTrue("a refusal still reaches the conversation", indexOf(h.desktop.rows(),"未受理：")>=0)
        assertEquals(1, h.desktop.announcements.size)
    }

    private fun fixture(name:String)=DeliveryFixture(File(folder.root,name))
    private fun indexOf(rows:JSONArray,text:String):Int {
        for(index in 0 until rows.length()) if(rows.getJSONObject(index).optString("content").contains(text)) return index
        return -1
    }
    private fun count(rows:JSONArray,text:String):Int =
        (0 until rows.length()).count{rows.getJSONObject(it).optString("content").contains(text)}
}
