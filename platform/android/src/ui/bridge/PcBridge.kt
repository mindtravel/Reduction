package com.mindtravel.reduction.ui.bridge

import com.mindtravel.reduction.core.journal.PersonalLog
import com.mindtravel.reduction.feature.pc.ui.PcController

class PcBridge(
    private val pc: PcController,
    private val journal: PersonalLog? = null
) {
    fun connect() {
        journal?.action("pc.connect")
        pc.connect()
    }

    fun isConnected(): Boolean = pc.isConnected()
    fun state(): String = pc.state()
    fun status(): String = pc.statusJson()

    fun info(id: String) {
        journal?.action("pc.info", "", id)
        pc.info(id)
    }

    fun exec(id: String, command: String) {
        // What was run is not logged; only that a command was run, and how long it was.
        journal?.action("pc.exec", "chars=${command.length}", id)
        pc.exec(id, command)
    }

    fun publish() {
        journal?.action("pc.publish")
        pc.publish()
    }

    fun confirmHostKey(id: String, host: String, port: Int, user: String, expected: String) =
        pc.confirmHostKey(id, com.mindtravel.reduction.hardware.pc.PcProfile(host, port, user), expected)

    fun publicKey(): String = pc.publicKey()

    fun close() = pc.close()
}
