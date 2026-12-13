package com.mindtravel.reduction.plugin.standard.cards

import java.net.URLConnection

fun attachmentType(name: String): String = when (name.substringAfterLast('.').lowercase()) {
    "md", "markdown" -> "text/markdown"
    "txt" -> "text/plain"
    else -> URLConnection.guessContentTypeFromName(name) ?: "application/octet-stream"
}

fun CardRepository.attachFile(card: String, name: String, bytes: ByteArray): String =
    attach(card, name, attachmentType(name), bytes.inputStream()).id.value
