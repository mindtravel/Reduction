package com.mindtravel.reduction.plugin.standard.cards

import com.mindtravel.reduction.runtime.loading.plugin.StandardPlugin

/** The backend contribution of the cards standard component. */
class CardsPlugin : StandardPlugin {
    override val id = "cards"
    override val capabilities = setOf("card-memory", "card-edit", "card-render", "card-reference")
}
