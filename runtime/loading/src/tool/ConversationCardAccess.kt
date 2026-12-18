package com.mindtravel.reduction.runtime.loading.tool

import com.mindtravel.reduction.runtime.api.card.CardLinks

/** One conversation turn's card capabilities; implemented by standard:cards and injected by the assembly. */
interface ConversationCardAccess {
    /** Stable token for the current card library scope; a change means the library has switched. */
    fun cardWriteScope(): String

    /** Whether a reference is readable under the current authorization. */
    fun mayRead(reference: String): Boolean

    /** Read a card by name or ID; null when it does not exist. */
    fun read(name: String): String?

    /** Current editable component ref at the 1-based directory block, or null when it does not exist. */
    fun pointerRef(cardId: String, block: Int): String?

    /** Save an image attachment and return its card media ID; null on failure. */
    fun saveMedia(bytes: ByteArray, extension: String): String?

    /** New read-card tools bound to the current authorization callback. */
    fun readTools(checkAccess: () -> Unit): List<ChatTool>

    /** The reply's available undo entries, folded to at most one per card. */
    fun availableUndos(undos: List<CardLinks.Undo>): List<CardLinks.Undo> = emptyList()

    /** The small card-change tool for the user's message [messageId]; [pointer] is its pointer context JSON. */
    fun quickEditTool(messageId: String, pointer: String?): ChatTool? = null

    /** The "已改 · 撤销" entry when [messageId] changed cards, or null. */
    fun messageUndo(messageId: String): CardLinks.Undo? = null
}
