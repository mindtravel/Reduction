package com.mindtravel.reduction.runtime.api.pc

import com.mindtravel.reduction.runtime.api.ApiException

data class PcCommandResult(val exitCode: Int, val stdout: String, val stderr: String) {
    init { require(exitCode >= 0) { "A command result needs a confirmed exit status" } }

    fun successOutput(): String {
        if (exitCode != 0) throw PcCommandFailed(this)
        return stdout
    }
}

class PcCommandFailed(val result: PcCommandResult) :
    ApiException("SSH 命令执行失败（退出码 ${result.exitCode}）")

enum class PcTransportPhase { CONNECT, CHANNEL, EXIT_STATUS, CONNECTION_CHANGED }

class PcTransportException(
    val phase: PcTransportPhase,
    val mayHaveExecuted: Boolean,
    message: String,
    cause: Throwable? = null
) : ApiException(message, cause)
