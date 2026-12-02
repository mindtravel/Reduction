package com.mindtravel.reduction.plugin.skill

internal actual fun promptDigest(source: String): String = java.security.MessageDigest.getInstance("SHA-256")
    .digest(source.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
