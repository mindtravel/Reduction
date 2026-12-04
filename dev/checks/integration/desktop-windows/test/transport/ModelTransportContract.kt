package com.mindtravel.reduction.checks.desktopwindows.transport

import com.mindtravel.reduction.checks.desktopwindows.pairing.verifyPhoneControlGrant

object ModelTransportContract {
    @JvmStatic fun main(args: Array<String>) {
        val folder = java.nio.file.Files.createTempDirectory("typed-transport-contract-").toFile()
        try { verifyPhoneControlGrant(folder) } finally { folder.deleteRecursively() }
        println("PASS existing phone contracts")
    }
}
