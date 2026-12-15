package com.mindtravel.reduction.runtime.loading.tool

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

    /** Whether an undo entry written for this card revision still applies. */
    fun undoState(cardId: String, revision: String): String = "missing"
}
