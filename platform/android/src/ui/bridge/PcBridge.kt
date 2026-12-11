package com.mindtravel.reduction.platform.android.ui.bridge

import com.mindtravel.reduction.logging.audit.PersonalLog
import com.mindtravel.reduction.platform.android.pc.ui.PcController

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

    fun confirmHostKey(id: String, host: String, port: Int, user: String, expected: String) =
        pc.confirmHostKey(id, com.mindtravel.reduction.runtime.api.pc.PcProfile(host, port, user), expected)

    fun publicKey(): String = pc.publicKey()

    fun close() = pc.close()
}
