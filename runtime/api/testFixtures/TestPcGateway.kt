package com.mindtravel.reduction.runtime.api.pc

/** The one paired-computer double: disconnected, with empty replies; a test overrides what it uses. */
open class TestPcGateway : PcGateway {
    override fun connect(profile: PcProfile) = Unit
    override fun isConnected() = false
    override fun info(profile: PcProfile) = PcInfo()
    override fun exec(profile: PcProfile, command: String) = ""
    override fun send(profile: PcProfile, command: String, input: ByteArray) = ""
    override fun publicKey() = ""
    override fun close() = Unit
}
