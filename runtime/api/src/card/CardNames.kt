package com.mindtravel.reduction.core.card

/** Shared card path validation for grants and repository operations. */
object CardNames {
    const val MAX_LENGTH = 60

    fun cleanName(raw: String): String? {
        val name = raw.trim()
        if (name.isEmpty() || name.length > MAX_LENGTH) return null
        if (name.any { it.isISOControl() }) return null
        // Folder and name are told apart by "/": tidied, so that the same place is always written the same way.
        val parts = name.split('/').map { it.trim() }
        if (parts.any { it.isEmpty() || it == "." || it == ".." || '\\' in it }) return null
        return parts.joinToString("/")
    }
}
