package com.mindtravel.reduction.app.desktophost.host

import org.json.JSONObject
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.time.Instant

/** A stand-in for a relay supervisor left by a previous Windows installation. */
object LegacyRelayFixture {
    @JvmStatic fun main(args: Array<String>) {
        val directory = File(args[0])
        directory.mkdirs()
        FileChannel.open(File(directory, "supervisor.lock").toPath(),
            StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
            channel.lock().use {
                val handle = ProcessHandle.current()
                val started = handle.info().startInstant().orElse(Instant.now()).toString()
                File(directory, "status.json").writeText(JSONObject().put("supervisor",
                    JSONObject().put("pid", handle.pid()).put("startedAt", started)).toString())
                File(directory, "ready").writeText("ok")
                val stop = File(directory, "supervisor.stop")
                val deadline = System.currentTimeMillis() + 30_000L
                while (!stop.isFile && System.currentTimeMillis() < deadline) Thread.sleep(20)
            }
        }
    }
}
