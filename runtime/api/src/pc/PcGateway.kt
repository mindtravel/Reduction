package com.mindtravel.reduction.runtime.api.pc

import com.mindtravel.reduction.runtime.api.CancelSignal
import java.io.File

interface PcGateway {
    /** The profile the upper layers should use for [legacy], for example a relay profile without a direct address. */
    fun profile(legacy: PcProfile): PcProfile = legacy
    /** Which transport currently serves this profile: "ssh" or "relay". */
    fun transport(profile: PcProfile): String = "ssh"
    fun connect(profile: PcProfile)
    fun connect(profile: PcProfile, cancellation: CancelSignal) {
        cancellation.ensureActive()
        connect(profile)
        cancellation.ensureActive()
    }
    fun confirmHostKey(profile: PcProfile, expected: String) { error("本机未提供 SSH 主机配对") }
    /** Puts a pending pairing back on the host key it had before an attempt. Null forgets it. */
    fun restoreHostKey(profile: PcProfile, key: String?) = Unit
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
    fun send(profile: PcProfile, command:String, input:ByteArray, cancellation:com.mindtravel.reduction.runtime.api.CancelSignal):String {
        cancellation.ensureActive()
        return send(profile,command,input).also { cancellation.ensureActive() }
    }

    /**
     * Runs [command] on the verified paired host and streams its standard output into
     * [destination]. [append] continues an interrupted download at the file's size.
     */
    fun receivePinned(profile: PcProfile, hostKey: String, command: String, destination: File,
                      append: Boolean = false, cancellation: CancelSignal? = null): PcCommandResult =
        error("当前连接不支持从电脑下载文件")
    fun publicKey(): String
    fun close()
}

