package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.plugin.harness.superagent.core.ActorRef
import com.mindtravel.reduction.plugin.harness.superagent.core.ThreadRef
import com.mindtravel.reduction.plugin.harness.superagent.core.Trigger
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.triggerMessage
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.ZoneId

class BetaPromptTimeTest {
    private val trigger = Trigger("t1", "assistant", listOf(ThreadRef("assistant", "chat")),
        ActorRef("assistant", "person"), true, "2026-12-14T21:38:45.000Z", "今天星期几", emptyMap())

    @Test fun modelFacingMessageCarriesLocalTimeAndTimeZoneInsteadOfOnlyUtc() {
        val zone = ZoneId.of("Asia/Shanghai")
        val prompt = JSONObject(betaPrompt(trigger, emptyList(), zone = zone))
        assertEquals("2026-12-14T21:38:45.000Z", prompt.getString("at"))
        assertEquals("2026-12-15T05:38:45+08:00", prompt.getString("local_time"))
        assertEquals("Asia/Shanghai", prompt.getString("time_zone"))
        val worker = triggerMessage(trigger, zone = zone)
        assertEquals("2026-12-15T05:38:45+08:00", worker.getString("local_time"))
        assertEquals("Asia/Shanghai", worker.getString("time_zone"))
    }
}
