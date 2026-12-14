package com.mindtravel.reduction.runtime.chat

/** The one turn-callback double: it keeps tokens, tool steps, completions and failures. */
open class TestChatCallbacks : ChatCallbacks {
    val tokens = mutableListOf<String>()
    val toolSteps = mutableListOf<String>()
    val completed = mutableListOf<String>()
    val failed = mutableListOf<String>()

    override fun onToken(text: String) {
        tokens += text
    }

    override fun onToolStarted(name: String, summary: String, arguments: String) {
        toolSteps += "$name｜$summary"
    }

    override fun onToolFinished(name: String, durationMs: Long, success: Boolean, result: String, handedTo: String?) = Unit

    override fun onCompleted(text: String) {
        completed += text
    }

    override fun onFailed(message: String) {
        failed += message
    }
}
