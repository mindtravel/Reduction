package com.mindtravel.reduction.plugin.standard.cards

import java.io.File
import java.net.URLConnection

fun attachmentType(name: String): String = when (name.substringAfterLast('.').lowercase()) {
    "md", "markdown" -> "text/markdown"
    "txt" -> "text/plain"
    else -> URLConnection.guessContentTypeFromName(name) ?: "application/octet-stream"
}

fun CardRepository.attachFile(card: String, name: String, bytes: ByteArray): String =
    attach(card, name, attachmentType(name), bytes.inputStream()).id.value

fun CardRepository.textAttachments(card: String): List<Pair<String,File>> =
    listAttachments(card).filter { it.filename.substringAfterLast('.').lowercase() in setOf("md","markdown","txt") }
        .map { it.filename to originalCopy(it) }
