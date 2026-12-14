package com.mindtravel.reduction.runtime.api.events

import org.junit.Assert.assertEquals
import org.junit.Test

/** The page and the pet both read the same partial event: finalized prefix plus current sentence. */
class VoicePartialEventTest {

    @Test
    fun theWireCarriesTheFinalizedPrefixAndTheTentativeSentenceSeparately() {
        val event = NativeEvent.VoicePartial("已定稿的一句。", "当前这一句")
        assertEquals("onVoicePartial", event.wire)
        assertEquals("已定稿的一句。", event.finalized)
        assertEquals("当前这一句", event.tentative)
        assertEquals(listOf("已定稿的一句。", "当前这一句"), event.arguments.toList())
    }

    @Test
    fun theSinkEmitsBothPartsInOrder() {
        val emitted = mutableListOf<NativeEvent>()
        val sink = object : EventSink {
            override fun emit(event: NativeEvent) { emitted += event }
        }
        sink.onVoicePartial("前缀", "暂定")
        val event = emitted.single() as NativeEvent.VoicePartial
        assertEquals("前缀", event.finalized)
        assertEquals("暂定", event.tentative)
        assertEquals(listOf("前缀", "暂定"), event.arguments.toList())
    }
}
