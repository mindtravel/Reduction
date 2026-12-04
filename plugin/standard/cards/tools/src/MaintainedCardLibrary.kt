package com.mindtravel.reduction.plugin.standard.cards.tools

import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.runtime.api.card.CardWriteTarget
import com.mindtravel.reduction.runtime.loading.tool.MaintainedCard
import com.mindtravel.reduction.runtime.loading.tool.MaintainedCards
import org.json.JSONObject

/** The card library as tool plugins see it: open a card, save it if nobody else changed it. */
class MaintainedCardLibrary(private val cards: CardRepository) : MaintainedCards {
    override fun open(name: String): MaintainedCard {
        val target = CardWriteTarget.read(cards, name, allowCreate = true)
        return object : MaintainedCard {
            override val content = target.content
            override fun save(document: String) =
                JSONObject(cards.submitCardWrite(target.request(document))).getString("status") in setOf("created", "saved")
        }
    }

    override fun requireShareable(name: String) { cards.requireShareable(name) }
}
