package com.mindtravel.reduction.plugin.standard.voice

import com.mindtravel.reduction.plugin.standard.voice.realtime.RealtimeModel
import com.mindtravel.reduction.plugin.standard.voice.realtime.RealtimeVoiceBinding
import com.mindtravel.reduction.plugin.standard.voice.realtime.RealtimeVoiceCatalog
import com.mindtravel.reduction.plugin.standard.voice.realtime.RealtimeVoiceSession
import com.mindtravel.reduction.plugin.standard.voice.realtime.VoiceModelSelection
import org.junit.Assert.*
import org.junit.Test

class RealtimeVoiceCatalogTest {
    private class Probe : RealtimeVoiceSession {
        val calls = mutableListOf<String>()
        override val isReady get() = calls.lastOrNull() != "close" && calls.isNotEmpty()
        override fun connect() { calls += "connect" }
        override fun beginTurn(turnId: String): Boolean { calls += "begin $turnId"; return true }
        override fun finishTurn(turnId: String) { calls += "finish $turnId" }
        override fun cancelTurn(turnId: String) { calls += "cancel $turnId" }
        override fun interrupt() { calls += "interrupt" }
        override fun close() { calls += "close" }
    }

    @Test fun sameModelIdOnTwoProvidersRoutesToTheSelectedSession() {
        val first = Probe()
        val second = Probe()
        val a = RealtimeModel("first", "live")
        val b = RealtimeModel("second", "live")
        val catalog = RealtimeVoiceCatalog(listOf(
            RealtimeVoiceBinding(a, "First Live") { first },
            RealtimeVoiceBinding(b, "Second Live") { second }
        ))
        assertEquals(mapOf(a to "First Live", b to "Second Live"), catalog.models)
        assertTrue(first.calls.isEmpty() && second.calls.isEmpty())
        catalog.open(b).use {
            assertTrue(it.beginTurn("one"))
            it.finishTurn("one")
            it.interrupt()
            it.beginTurn("two")
            it.cancelTurn("two")
        }
        assertEquals(listOf("connect","begin one","finish one","interrupt","begin two","cancel two","close"), second.calls)
        assertTrue(first.calls.isEmpty())
        assertThrows(IllegalArgumentException::class.java) { catalog.open(RealtimeModel("unknown","live")) }
        catalog.open(a).close()
        assertEquals(listOf("connect","close"), first.calls)
    }

    @Test fun duplicateIdentitiesAreRejectedBeforeOpeningAnyResource() {
        val binding = RealtimeVoiceBinding(RealtimeModel("provider","voice"),"Voice") { error("unexpected open") }
        assertThrows(IllegalArgumentException::class.java) { RealtimeVoiceCatalog(listOf(binding,binding)) }
    }

    @Test fun pickerChangesApplyAtTheNextTurnAndClassicModeReleasesTheSocket() {
        val a = RealtimeModel("a","voice")
        val b = RealtimeModel("b","voice")
        val first = Probe()
        val second = Probe()
        VoiceModelSelection(RealtimeVoiceCatalog(listOf(
            RealtimeVoiceBinding(a,"A") { first }, RealtimeVoiceBinding(b,"B") { second }
        ))).use { picker ->
            assertNull(picker.sessionForNextTurn())
            picker.select(a)
            val ongoing = picker.sessionForNextTurn()!!
            ongoing.beginTurn("one")
            picker.select(b)
            ongoing.finishTurn("one")
            assertEquals(listOf("connect","begin one","finish one"), first.calls)
            assertTrue(second.calls.isEmpty())
            assertSame(second, picker.sessionForNextTurn())
            assertSame(second, picker.sessionForNextTurn())
            assertEquals("close",first.calls.last())
            picker.select(null)
            assertNull(picker.sessionForNextTurn())
            assertEquals(listOf("connect","close"),second.calls)
        }
    }
}
