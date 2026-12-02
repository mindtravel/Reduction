package com.mindtravel.reduction.plugin.standard.chat.conversation

/** The explicit closing question of a text-only reply, including one also sent to speech. */
internal fun confirmationInReply(text:String):String? {
    val last=text.trim().lineSequence().lastOrNull()?.trim().orEmpty()
    if(!last.endsWith("？") && !last.endsWith("?"))return null
    val question=last.substringAfterLast('。').substringAfterLast('！').trim()
    return question.takeIf { it.length in 2..500 && !it.startsWith('>') && !it.startsWith('\u0060') }
}
