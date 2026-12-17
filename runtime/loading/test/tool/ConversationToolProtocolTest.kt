package com.mindtravel.reduction.runtime.loading.tool

import com.mindtravel.reduction.runtime.api.materials.CardId
import com.mindtravel.reduction.runtime.api.card.CardLinks
import com.mindtravel.reduction.runtime.api.materials.CardLifecycleReceipt
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class ConversationToolProtocolTest {
    private fun card(id: String, name: String) = JSONObject().put("id", id).put("name", name)
    private fun receipt(action: String, from: String?, to: String?) =
        CardLifecycleReceipt("op-1", action, CardId("card-one"), from, to, "a".repeat(64), "b".repeat(64), null)
            .proof(from ?: to.orEmpty()).toString()

    @Test fun searchingAndReadingCardsIsNotCardOutput() {
        val page = JSONObject().put("status", "matches").put("total", 40)
            .put("cards", JSONArray((1..40).map { card("card-$it", "卡$it") })).toString()
        val read = JSONObject().put("status", "found").put("card", card("card-one", "甲")).put("text", "正文").toString()
        assertEquals(emptyList<CardLinks.Link>(), ConversationToolProtocol.receiptCardLinks("search_cards", page))
        assertEquals(emptyList<CardLinks.Link>(), ConversationToolProtocol.receiptCardLinks("read_card", read))
        // The same shapes under another tool name are still lookups, not changes.
        assertEquals(emptyList<CardLinks.Link>(), ConversationToolProtocol.receiptCardLinks("card", page))
        assertEquals(emptyList<CardLinks.Link>(), ConversationToolProtocol.receiptCardLinks("card", read))
    }

    @Test fun aMovedOrRestoredCardLinksAtItsNewPath() {
        assertEquals(listOf(CardLinks.link("card-one", "归档/甲")),
            ConversationToolProtocol.receiptCardLinks("card", receipt("move", "甲", "归档/甲")))
        assertEquals(listOf(CardLinks.link("card-one", "甲")),
            ConversationToolProtocol.receiptCardLinks("card", receipt("restore", null, "甲")))
    }

    @Test fun aDeletedCardAndOtherReceiptsDoNotLink() {
        assertEquals(emptyList<CardLinks.Link>(),
            ConversationToolProtocol.receiptCardLinks("card", receipt("delete", "甲", null)))
        assertEquals(emptyList<CardLinks.Link>(), ConversationToolProtocol.receiptCardLinks("card", "已保存"))
        assertEquals(emptyList<CardLinks.Link>(), ConversationToolProtocol.receiptCardLinks("card",
            JSONObject().put("action", "card.list").put("cardId", "card-one").put("toPath", "甲").toString()))
    }
}
