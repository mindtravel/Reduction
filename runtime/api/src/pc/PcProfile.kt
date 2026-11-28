package com.mindtravel.reduction.hardware.pc

data class PcProfile(
    val host: String,
    val port: Int = 22,
    val user: String
) {
    val syncOnly: Boolean get() = user == "reduction-sync"
}
