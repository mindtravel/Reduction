package com.mindtravel.reduction.plugin.harness.superagent.runtime

import com.mindtravel.reduction.plugin.harness.superagent.runtime.infra.Health
import com.mindtravel.reduction.plugin.harness.superagent.runtime.infra.HealthBoard
import org.junit.Assert.*
import org.junit.Test

class SuperAgentHealthTest {
    @Test fun aNameHasOneWriter() {
        val board=HealthBoard(); board.claim("worker")
        try { board.claim("worker"); fail("Duplicate writer") } catch (_: IllegalStateException) {}
    }
    @Test fun aReleasedWriterCannotOverwriteItsReplacement() {
        val board=HealthBoard(); val old=board.claim("worker",Health("error","old")); old.release()
        val current=board.claim("worker",Health("ready","new"))
        old.set(Health("error","late")); old.release()
        assertEquals("new",current.get()!!.detail); assertEquals("new",old.get()!!.detail)
    }
    @Test fun theReadOnlyViewReflectsCurrentEntries() {
        val board=HealthBoard(); val view=board.all; val entry=board.claim("worker")
        entry.set(Health("ready","ok")); assertEquals("ok",view.getValue("worker").detail)
        entry.release(); assertFalse(view.containsKey("worker"))
    }
}
