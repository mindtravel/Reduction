package com.mindtravel.reduction.runtime.api.pc

data class PcProfile(
    val host: String,
    val port: Int = defaultPort,
    val user: String
) {
    companion object {
        private val defaultPort: Int by lazy {
            val defaults = requireNotNull(PcProfile::class.java.getResourceAsStream("/release/ssh-port.txt"))
            defaults.bufferedReader(Charsets.UTF_8).use { it.readText().trim().toInt() }
        }
    }

    val syncOnly: Boolean get() = user == "reduction-sync"
}
