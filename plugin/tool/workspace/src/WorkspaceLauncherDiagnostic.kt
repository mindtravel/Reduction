package com.mindtravel.reduction.plugin.tool.workspace

import java.nio.charset.StandardCharsets.UTF_16LE
import java.nio.charset.StandardCharsets.UTF_8

/** A Windows launcher can write UTF-16LE notices before the child's UTF-8 diagnostics. */
internal fun workspaceLauncherDiagnostic(bytes: ByteArray): String {
    val prefix = "wsl:".toByteArray(UTF_16LE)
    val launcherNotices = mutableListOf<String>()
    var offset = 0
    while (bytes.size - offset >= prefix.size) {
        val start = if (bytes[offset] == 0xff.toByte() && bytes[offset + 1] == 0xfe.toByte()) offset + 2 else offset
        if (bytes.size - start < prefix.size || !prefix.indices.all { bytes[start + it] == prefix[it] }) break
        var lineEnd = start + prefix.size
        while (lineEnd + 1 < bytes.size && !(bytes[lineEnd] == 10.toByte() && bytes[lineEnd + 1] == 0.toByte())) {
            lineEnd += 2
        }
        launcherNotices += String(bytes, start, lineEnd - start, UTF_16LE).trim()
        offset = minOf(lineEnd + 2, bytes.size)
    }
    val childDiagnostic = String(bytes, offset, bytes.size - offset, UTF_8).trim()
    return childDiagnostic.ifEmpty { launcherNotices.joinToString("\n") }
        .filter { it == '\n' || it == '\t' || !it.isISOControl() }.take(4000)
}
