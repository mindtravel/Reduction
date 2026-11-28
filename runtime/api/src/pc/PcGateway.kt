package com.mindtravel.reduction.hardware.pc

import com.mindtravel.reduction.core.CancelSignal

interface PcGateway {
    fun connect(profile: PcProfile)
    fun connect(profile: PcProfile, cancellation: CancelSignal) {
        cancellation.ensureActive()
        connect(profile)
        cancellation.ensureActive()
    }
    fun confirmHostKey(profile: PcProfile, expected: String) { error("本机未提供 SSH 主机配对") }
    fun isConnectedTo(profile: PcProfile): Boolean = isConnected()
    fun isConnected(): Boolean
    val requiresPairedHostKey: Boolean get() = false
    fun pairedHostKey(profile: PcProfile): String? = null
    fun sendToPinnedHost(profile: PcProfile, hostKey: String, command: String, input: ByteArray, cancellation: CancelSignal? = null): String =
        error("当前连接不支持手机助手配对")
    /** Compatibility for gateways whose existing method returns only a successful protocol body. */
    fun executePinned(profile: PcProfile, hostKey: String, command: String, input: ByteArray,
                      cancellation: CancelSignal? = null): PcCommandResult =
        PcCommandResult(0, sendToPinnedHost(profile, hostKey, command, input, cancellation), "")
    fun info(profile: PcProfile): PcInfo
    fun exec(profile: PcProfile, command: String): String

    /** Runs [command] on the computer with [input] as its standard input. */
    fun send(profile: PcProfile, command: String, input: ByteArray): String
    fun send(profile: PcProfile, command:String, input:ByteArray, cancellation:com.mindtravel.reduction.core.CancelSignal):String {
        cancellation.ensureActive()
        return send(profile,command,input).also { cancellation.ensureActive() }
    }
    fun watchUpdates(
        profile: PcProfile,
        manifestUrl: String,
        onLine: (String) -> Unit
    ): AutoCloseable
    fun publicKey(): String
    fun close()
}

object PcModelCommands {
    // Runs on the paired Windows computer, locally or through the phone's existing SSH link.
    const val DOT = "/mnt/c/Windows/System32/curl.exe --no-buffer --noproxy '*' --silent --show-error --write-out '\\nDOT_HTTP=%{http_code}\\n' --max-time 180 -H 'Content-Type: application/json' --data-binary @- http://127.0.0.1:8788/v1/responses"
}
