package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.plugin.device.desktopcapture.CapturePurpose
import org.junit.Assert.assertEquals
import org.junit.Test

class DictationTest {
    @Test fun oneFinalDeliveryAndNoChatOnFallback() {
        fun verify(purpose: CapturePurpose, expected: String, write: () -> String) {
            val lines = mutableListOf<Pair<String,String>>()
            var calls = 0
            deliverPetTranscript(purpose,"原话",{ calls++; write() }) { text,kind -> lines.add(kind to text) }
            if (purpose == CapturePurpose.Chat) {
                assertEquals(0,calls)
                assertEquals(listOf("transcript" to "原话"),lines)
                println("IME_TRACE IM02=Chat")
            } else {
                assertEquals(1,calls)
                assertEquals(listOf("dictation-progress" to "整理中…","dictation" to expected),lines)
                println("IME_TRACE IM01=Writing "+if(expected=="原话") "IM04=Original" else "IM03=Written")
            }
        }
        verify(CapturePurpose.Chat,"原话") { error("unexpected") }
        verify(CapturePurpose.Dictation,"整理稿") { "整理稿" }
        verify(CapturePurpose.Dictation,"原话") { " " }
        verify(CapturePurpose.Dictation,"原话") { error("offline") }
    }
}
