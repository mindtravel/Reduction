package com.mindtravel.reduction.app.desktop

import com.mindtravel.reduction.hardware.pc.PcGateway
import com.mindtravel.reduction.hardware.pc.PcInfo
import com.mindtravel.reduction.hardware.pc.PcProfile

class LocalShell : PcGateway {
    override fun exec(profile: PcProfile, command: String): String = run(command, null)
    override fun send(profile: PcProfile, command: String, input: ByteArray): String = run(command, input)

    override fun send(profile:PcProfile, command:String, input:ByteArray, cancellation:com.mindtravel.reduction.core.CancelSignal):String = run(command,input,cancellation)

    internal fun run(command: String, input: ByteArray?, cancellation:com.mindtravel.reduction.core.CancelSignal?=null,
                     onLine: ((String) -> Unit)? = null): String {
        val process = ProcessBuilder("sh", "-c", command).redirectErrorStream(true).start()
        val subscription=cancellation?.onCancel { process.descendants().use { children -> children.forEach { it.destroyForcibly() } }; process.destroyForcibly() }
        try {
            cancellation?.ensureActive()
            process.outputStream.use { if (input != null) it.write(input) }
            val output = process.inputStream.bufferedReader().use { reader ->
                if (onLine == null) reader.readText() else { reader.forEachLine(onLine); "" }
            }
            process.waitFor()
            return output
        } finally {
            subscription?.close()
            if (process.isAlive) process.destroyForcibly()
        }
    }

    override fun connect(profile: PcProfile) = Unit
    override fun isConnected() = true
    override fun info(profile: PcProfile): PcInfo = throw UnsupportedOperationException()
    override fun watchUpdates(profile: PcProfile, manifestUrl: String, onLine: (String) -> Unit) = AutoCloseable { }
    override fun publicKey() = ""
    override fun close() = Unit
}
