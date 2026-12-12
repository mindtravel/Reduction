package com.mindtravel.reduction.runtime.api.io

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException

/** Only a confirmed missing path is an absent document. Other read failures remain observable. */
fun File.readTextIfPresent(): String? = try {
    Files.newBufferedReader(toPath()).use { it.readText() }
} catch (e: NoSuchFileException) {
    if (!Files.notExists(toPath(),LinkOption.NOFOLLOW_LINKS)) throw e
    null
}
