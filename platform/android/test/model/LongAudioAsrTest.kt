package com.mindtravel.reduction.platform.android.model

import com.mindtravel.reduction.plugin.model.adapters.DeepSeekHttp

import com.mindtravel.reduction.data.files.media.WavEncoder
import com.mindtravel.reduction.data.files.media.WavPcm
import com.mindtravel.reduction.plugin.standard.voice.model.DeepSeekAudioApi
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream

class LongAudioAsrTest {
    private fun gateway(reply: (ByteArray) -> String): DeepSeekAudioApi {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val upload = chain.request().body as MultipartBody
            val data = Buffer().also { upload.part(0).body.writeTo(it) }.readByteArray()
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(JSONObject().put("text",reply(data)).toString().toResponseBody()).build()
        }.build()
        return DeepSeekAudioApi(DeepSeekHttp(client,"http://127.0.0.1"))
    }

    @Test fun reported127860msIsSplitWithoutLosingSamples() {
        val rate = 16000
        val pcm = ByteArray(rate * 127860 / 1000 * 2) { (it % 127).toByte() }
        val source = WavEncoder.pcm16ToWav(pcm,rate)
        val sent = ByteArrayOutputStream()
        var calls = 0
        val api = gateway { data ->
            val part = WavPcm.parse(data)
            assertTrue(part.durationMs in 1..120000)
            assertEquals(rate,part.sampleRate)
            sent.write(part.data)
            if (++calls == 1) "第一段。" else "第二段。"
        }
        assertEquals("第一段。第二段。",api.transcribe("fixture",source))
        assertEquals(2,calls)
        assertArrayEquals(pcm,sent.toByteArray())
    }

    @Test fun exactLimitSendsOriginalAndFailureDoesNotReturnPartialTranscript() {
        val rate = 1000
        val original = WavEncoder.pcm16ToWav(ByteArray(rate*120*2),rate)
        var calls = 0
        assertEquals("whole",gateway {
            calls++
            assertArrayEquals(original,it)
            "whole"
        }.transcribe("fixture",original))
        assertEquals(1,calls)
        calls = 0
        val failSecond = gateway { if (++calls == 2) throw java.io.IOException("part failed") else "partial" }
        val long = WavEncoder.pcm16ToWav(ByteArray(rate*250*2),rate)
        assertTrue(runCatching { failSecond.transcribe("fixture",long) }.isFailure)
        assertEquals(2,calls)
    }
}
