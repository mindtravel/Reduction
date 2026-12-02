package com.mindtravel.reduction.plugin.device.desktopcapture

import com.mindtravel.reduction.plugin.device.desktopcapture.CaptureCoordinator
import com.mindtravel.reduction.plugin.device.desktopcapture.CaptureFrameInput
import com.mindtravel.reduction.plugin.device.desktopcapture.CaptureRecording
import com.mindtravel.reduction.plugin.device.desktopcapture.DesktopRealtimeCapture
import com.mindtravel.reduction.runtime.api.desktop.CaptureFailure

import com.mindtravel.reduction.runtime.api.audio.PcmInput
import com.mindtravel.reduction.plugin.standard.voice.realtime.RealtimeModel
import com.mindtravel.reduction.plugin.standard.voice.realtime.RealtimeVoiceBinding
import com.mindtravel.reduction.plugin.standard.voice.realtime.RealtimeVoiceCatalog
import com.mindtravel.reduction.plugin.standard.voice.realtime.RealtimeVoiceSession
import java.util.concurrent.Executors
import java.util.UUID
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class DesktopRealtimeCaptureTest {
    @Test fun aLeasedNativeRecordingStreamsBeforeCommitAndNeverEntersAsr() {
        val serial = Executors.newSingleThreadExecutor()
        val input = CaptureFrameInput()
        val received = mutableListOf<Short>()
        val events = mutableListOf<String>()
        val model = RealtimeModel("fixture","live")
        val provider = RealtimeVoiceBinding(model,"Fixture") { object : RealtimeVoiceSession {
            override val isReady = true
            override fun connect() { events += "connect" }
            override fun beginTurn(turnId: String) = input.start(PcmInput.Route.DEFAULT,{ received += it.toList() },{ error(it) })
            override fun finishTurn(turnId: String) { input.stop(); events += "finish" }
            override fun cancelTurn(turnId: String) { input.cancel(); events += "cancel" }
            override fun interrupt() { events += "interrupt" }
            override fun close() { input.stop(); events += "close" }
        } }
        val wav = java.io.ByteArrayOutputStream().also { bytes ->
            fun word(value: Int) { bytes.write(value); bytes.write(value ushr 8) }
            fun integer(value: Int) { word(value); word(value ushr 16) }
            bytes.write("RIFF".toByteArray()); integer(3236); bytes.write("WAVEfmt ".toByteArray())
            integer(16); word(1); word(1); integer(16000); integer(32000); word(2); word(16)
            bytes.write("data".toByteArray()); integer(3200); bytes.write(ByteArray(3200))
        }.toByteArray()
        val service = DesktopRealtimeCapture(serial,RealtimeVoiceCatalog(listOf(provider)),input,{ frames ->
            frames(byteArrayOf(1)); frames(byteArrayOf(2,3,4))
            object : CaptureRecording { override fun awaitReady() = true; override fun release() = wav }
        })
        fun id() = UUID.randomUUID().toString()
        try {
            CaptureCoordinator({error("ordinary microphone route")},{error("ordinary ASR route")},worker=java.util.concurrent.Executor { it.run() },
                diagnostics={null},realtime=service).use { coordinator ->
                val owner = coordinator.register(JSONObject().put("protocol",2).put("ownerId",id()).put("kind","Page"))
                fun request() = JSONObject().put("ownerId",owner.getString("ownerId")).put("token",owner.getString("token"))
                    .put("epoch",owner.getString("epoch"))
                assertThrows(CaptureFailure::class.java) {
                    coordinator.realtimeCommand(request().put("token","wrong").put("action","select"))
                }
                coordinator.realtimeCommand(request().put("action","select").put("provider","fixture").put("model","live"))
                var sequence = 0
                val turn = id()
                fun command(action: String) = request().put("action",action).put("captureId",turn)
                    .put("sequence",++sequence).put("commandId",id())
                coordinator.command(command("Begin").put("source","HostMicrophone").put("purpose","Realtime"))
                assertEquals(listOf<Short>(513,1027),received)
                assertEquals(listOf("connect"),events)
                coordinator.command(command("PrepareSend"))
                val commit = command("CommitSend")
                coordinator.command(commit)
                coordinator.command(commit)
                assertEquals(listOf("connect","finish"),events)
            }
            assertEquals(listOf("connect","finish","close"),events)
        } finally { serial.shutdownNow() }
    }
}
