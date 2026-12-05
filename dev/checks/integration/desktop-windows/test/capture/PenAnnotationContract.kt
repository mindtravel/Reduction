package com.mindtravel.reduction.checks.desktopwindows.capture

import com.mindtravel.reduction.plugin.device.desktopcapture.CaptureCoordinator
import com.mindtravel.reduction.plugin.device.desktopcapture.CaptureOwner
import com.mindtravel.reduction.plugin.device.desktopcapture.PenAnnotationAccess
import com.mindtravel.reduction.plugin.device.desktopcapture.PenAnnotations
import com.mindtravel.reduction.runtime.api.desktop.CaptureFailure

import org.json.JSONObject
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.UUID
import javax.imageio.ImageIO

object PenAnnotationContract {
    @JvmStatic fun main(args: Array<String>) {
        val pending = ArrayDeque<() -> Unit>()
        val png = ByteArrayOutputStream().also {
            val image = BufferedImage(8,8,BufferedImage.TYPE_INT_RGB)
            image.setRGB(3,4,0xff007a)
            ImageIO.write(image,"png",it)
        }.toByteArray()
        val audio = ByteBuffer.allocate(3244).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray()); putInt(3236); put("WAVEfmt ".toByteArray()); putInt(16)
            putShort(1); putShort(1); putInt(16000); putInt(32000); putShort(2); putShort(16)
            put("data".toByteArray()); putInt(3200)
        }.array()
        val image = Base64.getEncoder().encodeToString(png)
        val wav = Base64.getEncoder().encodeToString(audio)
        var enabled = true
        var calls = 0
        var failAudio = false
        val turns = mutableListOf<Pair<String,String>>()
        var autoStart = false
        // Contract test that drives the production class directly because the class has no plugin-facing factory; changing the constructor must change this test.
        val host = PenAnnotations({PenAnnotationAccess(enabled,enabled && autoStart)},{"fixture skill"},pending::addLast,{ bytes ->
            check(bytes.contentEquals(audio)); calls++
            if (failAudio) error("fixture ASR failed")
            "圈里是什么"
        }, { id, text, snapshot, skill, allowed ->
            check(allowed() && snapshot == image && skill == "fixture skill")
            turns.add(id to text)
        }, { _, _ -> null })
        fun request(id: String, word: String? = null) = JSONObject().put("action","submit").put("id",id).put("png",image)
            .apply { if (word == null) put("wav",wav) else put("text",word) }
        fun state(id: String) = host.handle(JSONObject().put("action","status").put("id",id))
        val first = UUID.randomUUID().toString()
        val second = UUID.randomUUID().toString()
        fun availability() = host.handle(JSONObject().put("action","available"))
        check(availability().getBoolean("enabled") && !availability().getBoolean("autoStart"))
        autoStart = true
        check(availability().getBoolean("autoStart"))
        check(calls == 0 && turns.isEmpty() && pending.isEmpty())
        repeat(3) { check(host.handle(request(first)).getString("state") == "processing") }
        check(pending.size == 1)
        pending.removeFirst()()
        check(turns == listOf(first to "圈里是什么") && calls == 1)
        check(host.handle(request(first)).getString("state") == "sent")
        host.finished(PenAnnotations.TRACE_PREFIX + second,true,"另一个回答")
        check(state(first).getString("state") == "sent")
        host.finished(PenAnnotations.TRACE_PREFIX + first,true,"数字七")
        check(state(first).getString("text") == "数字七")
        failAudio = true
        host.handle(request(second)); pending.removeFirst()()
        check(state(second).getString("state") == "needs-text")
        host.handle(request(second))
        check(pending.isEmpty())
        host.handle(request(second,"核对数字")); pending.removeFirst()()
        check(turns.last() == (second to "核对数字") && calls == 2)
        val third = UUID.randomUUID().toString()
        host.handle(request(third))
        enabled = false
        host.revokeIfDisabled()
        enabled = true
        pending.removeFirst()()
        check(calls == 2 && turns.size == 2 && state(third).getString("state") == "error")
        enabled = false
        check(!host.handle(JSONObject().put("action","available")).getBoolean("enabled"))
        check(runCatching { host.handle(request(third)) }.exceptionOrNull() is PenAnnotations.Rejected)
        enabled = true
        check(runCatching { host.handle(request(UUID.randomUUID().toString()).put("png",wav)) }.isFailure)
        check(pending.isEmpty())
        nativeMicrophoneLease()
        println("PASS annotation confirmation, deduplication, scoped result, ASR recovery and revocation")
    }

    private fun nativeMicrophoneLease() {
        // Contract test that drives the production class directly because the class has no plugin-facing factory; changing the constructor must change this test.
        CaptureCoordinator(null,{ error("Unconfirmed audio reached the submit handler") }).use { coordinator ->
            fun id() = UUID.randomUUID().toString()
            fun owner(kind: String) = coordinator.register(JSONObject().put("protocol",2).put("ownerId",id()).put("kind",kind))
            val pet = owner("Pet")
            val page = owner("Page")
            val capture = id()
            fun command(who: JSONObject, seq: Int, action: String, source: String, purpose: String) =
                coordinator.command(JSONObject().put("ownerId",who.getString("ownerId")).put("epoch",who.getString("epoch"))
                    .put("token",who.getString("token")).put("commandId",id()).put("sequence",seq)
                    .put("action",action).put("captureId",capture).put("source",source).put("purpose",purpose))
            command(pet,1,"Begin","NativeStream","Annotation")
            check(coordinator.isRecording(CaptureOwner.Pet))
            val busy = runCatching { command(page,1,"Begin","BrowserStream","Chat") }.exceptionOrNull() as CaptureFailure
            check(busy.code == "Busy")
            val rejected = runCatching { command(pet,2,"CommitSend","NativeStream","Annotation") }.exceptionOrNull() as CaptureFailure
            check(rejected.code == "UseAnnotationSubmit")
            coordinator.revokeAnnotation()
            check(!coordinator.isRecording(CaptureOwner.Pet))
            command(page,2,"Begin","BrowserStream","Chat")
            check(coordinator.isRecording(CaptureOwner.Page))
            command(page,3,"Discard","BrowserStream","Chat")
        }
    }
}
