package com.mindtravel.reduction.runtime.api.events

/** Told when a reply begins and when it is completely over (generated and spoken). */
interface ReplyObserver {
    fun onReplyStarted(id: String)
    fun onReplyEnded(id: String, ok: Boolean)
}
