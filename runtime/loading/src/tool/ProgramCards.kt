package com.mindtravel.reduction.runtime.loading.tool

/** Lets a tool keep the one card it owns up to date, without knowing the card library. */
fun interface ProgramCards {
    /** Replaces the card called [name] with [markdown]; [purpose] says what the card is for. */
    fun write(name: String, markdown: String, purpose: String)
}

/** Lets a tool keep a card in step with an outside source, without knowing the card library. */
interface MaintainedCards {
    /** Opens the card called [name], which need not exist yet. */
    fun open(name: String): MaintainedCard

    /** Throws unless the card called [name] may be published outside this library. */
    fun requireShareable(name: String)
}

/** One card as it stood when it was opened. */
interface MaintainedCard {
    /** The card's document, or null when the card does not exist yet. */
    val content: String?

    /** Saves [document]; false when the card changed or was locked since it was opened. */
    fun save(document: String): Boolean
}

/** A tool that owns an entry card written at startup, exposed without naming the concrete tool class. */
interface StartupCardWriter {
    fun writeStartupCard()
}
