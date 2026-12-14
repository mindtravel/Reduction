package com.mindtravel.reduction.runtime.loading.tool

/** Lets a tool keep the one card it owns up to date, without knowing the card library. */
fun interface ProgramCards {
    /** Replaces the card called [name] with [markdown]; [purpose] says what the card is for. */
    fun write(name: String, markdown: String, purpose: String)
}

/** A tool that owns an entry card written at startup, exposed without naming the concrete tool class. */
interface StartupCardWriter {
    fun writeStartupCard()
}
