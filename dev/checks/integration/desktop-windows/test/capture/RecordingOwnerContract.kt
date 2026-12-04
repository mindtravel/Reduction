package com.mindtravel.reduction.checks.desktopwindows.capture

import com.mindtravel.reduction.app.desktopsuperagent.host.DesktopRuntime
import com.mindtravel.reduction.platform.windows.WindowsMicrophones
import com.mindtravel.reduction.platform.windows.WindowsPcm
import com.mindtravel.reduction.runtime.api.desktop.CaptureFailure

import java.io.File
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/** A blocked audio driver can never notice a broken stdout pipe by writing again. */
object BlockedRecordingFixture {
    @JvmStatic fun main(args: Array<String>) {
        WindowsPcm.recordWhileOwned {
            println("capture open")
            CountDownLatch(1).await()
        }
    }
}

internal fun verifyRecordingOwner() {
    val executable = if (DesktopRuntime.platform.execution.nativeWorkspacePaths) "java.exe" else "java"
    val java = File(System.getProperty("java.home"), "bin/$executable")
    val child = ProcessBuilder(java.path, "-cp", System.getProperty("java.class.path"),
        BlockedRecordingFixture::class.java.name).redirectError(ProcessBuilder.Redirect.INHERIT).start()
    try {
        val ready = CompletableFuture.supplyAsync { child.inputStream.bufferedReader().readLine() }
        check(ready.get(10, TimeUnit.SECONDS) == "capture open")
        check(child.isAlive)
        child.outputStream.close()
        check(child.waitFor(5, TimeUnit.SECONDS)) { "Recording helper survived loss of its owner" }
        check(child.exitValue() == 0)
    } finally {
        child.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
    }
}

internal fun verifyWindowsMicrophoneSelection() {
    val root = Files.createTempDirectory("reduction-microphone-").toFile()
    val file = File(root, "input")
    val clip = WindowsPcm.Input("mic-" + "a".repeat(64), "USB lavalier")
    val internal = WindowsPcm.Input("mic-" + "b".repeat(64), "Built-in array")
    var connected = listOf(clip, internal)
    fun create() = WindowsMicrophones(file) { connected }
    fun choose(id: String) = JSONObject().put("id", id)
    try {
        val settings = create()
        check(settings.captureInput() == null)
        check(settings.settings(choose(clip.id)).getString("selected") == clip.id) // WINMIC01
        val reopened = create()
        check(reopened.captureInput() == clip.id)

        connected = listOf(internal)
        val disconnected = reopened.settings(JSONObject())
        check(disconnected.getString("selected") == clip.id) // WINMIC02
        check(disconnected.getJSONArray("devices").length() == 2)
        fun expectDisconnected(work: () -> Any?) {
            val error = runCatching(work).exceptionOrNull() as? CaptureFailure
            check(error?.code == "MicrophoneDisconnected")
        }
        expectDisconnected { reopened.captureInput() }
        expectDisconnected { reopened.settings(choose(clip.id)) }

        connected = listOf(internal, clip)
        check(reopened.captureInput() == clip.id) // WINMIC03
        connected = listOf(internal)
        check(reopened.settings(choose("system")).getString("selected") == "system") // WINMIC04
        check(create().captureInput() == null)
    } finally {
        Files.deleteIfExists(file.toPath())
        Files.deleteIfExists(root.toPath())
    }
}
