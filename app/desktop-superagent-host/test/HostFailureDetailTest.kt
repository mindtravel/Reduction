package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.runtime.api.settings.ModelApi
import com.mindtravel.reduction.runtime.api.settings.RoleModelProfile
import com.mindtravel.reduction.runtime.api.settings.RoleModels
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HostFailureDetailTest {
    @Test fun launchFailureShowsOneReadableDetailLineWithHomeShortened() {
        val previous = System.getProperty("user.home")
        try {
            System.setProperty("user.home", "C:\\Users\\x")
            val detail = "fatal: failed to stat '  \t   C:/Users/x/.local/share/reduction/native-runtime/superagent-beta': Permission denied"
            val failure = HostFailure.launch(detail)
            val line = failure.display
            assertTrue(line.contains("执行环境没能启动（execution_environment_unavailable）："))
            assertTrue(line.contains("~/.local/share/reduction/native-runtime/superagent-beta"))
            assertFalse(line.contains("C:/Users/x"))
            assertFalse(line.contains("\n"))
            assertFalse(line.contains("  "))
            assertTrue(failure.sentence.contains("执行环境没能启动："))
            assertFalse(failure.sentence.contains("execution_environment_unavailable"))
        } finally {
            if (previous == null) System.clearProperty("user.home") else System.setProperty("user.home", previous)
        }
    }

    @Test fun detailUsesFirstLineCollapsesWhitespaceAndStopsAt160Characters() {
        val long = "fatal: " + "很长的说明 ".repeat(60) + "\nsecond line should disappear"
        val line = HostFailure.readableDetail(long)
        assertEquals(160, line.codePointCount(0, line.length))
        assertFalse(line.contains("second line"))
        assertEquals("first", HostFailure.readableDetail("  first \t\n second\nthird"))
        assertEquals("first line with spaces", HostFailure.readableDetail("  first \t line with   spaces  "))
        assertEquals("fatal: failed 空格", HostFailure.readableDetail("fatal: failed \t 空格"))
    }

    @Test fun diagnosticsKeepTheFullRedactedDetailRatherThanTheShortDisplay() {
        val key = "sk-diagnostic-secret-key"
        val profile = RoleModelProfile("deepseek", mapOf("deepseek" to ModelApi("https://fixture.invalid/v1", "model", key)))
        val roles = RoleModels(profile, profile, profile)
        val diagnostics = WorkspaceModelDiagnostics({ roles }, { _, _, _ -> })
        val detail = "fatal: " + "很长的说明 ".repeat(40) + "\nstack frame two\nleaked " + key
        val value = diagnostics.failureDetail(HostFailureException(HostFailure.launch(detail)))
        assertTrue("full first line must stay longer than display limit", value.length > 160)
        assertTrue(value.contains("stack frame two"))
        assertFalse(value.contains(key))
        assertEquals(1, value.split("stack frame two").size - 1)
    }

    @Test fun modelAndStoppedDetailLinesAreShownWithoutRepeatingPlainReason() {
        val model = HostFailure.model("provider exploded with detail", "provider exploded with detail")
        assertEquals(1, Regex("provider exploded with detail").findAll(model.display).count())
        assertTrue(model.display.startsWith("模型请求失败：provider exploded with detail（model_request_failed）"))
        val stop = HostFailure.stopped("用户要求停止")
        assertTrue(stop.display.contains("被停止（ticket_stopped）：用户要求停止"))
        assertTrue(stop.sentence.contains("被停止：用户要求停止"))
    }

    @Test fun aUsedUpQuotaIsStatedInTheServicesOwnSentenceAndNeverRetried() {
        val quota = com.mindtravel.reduction.runtime.api.QuotaExhaustedException("Fixture",
            com.mindtravel.reduction.runtime.api.QuotaExhaustedException.Kind.BALANCE)
        val wrapped = com.mindtravel.reduction.runtime.api.model.ModelFailure(
            com.mindtravel.reduction.runtime.api.model.ModelFailureKind.PROVIDER_FAILURE, quota.message.orEmpty(), quota)
        assertTrue(com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.quotaFailure(wrapped) === quota)
        assertFalse(com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.transientFailure(wrapped))
        val failure = HostFailure.quota(quota.message.orEmpty(), quota.message.orEmpty())
        assertEquals(HostFailure.QUOTA, failure.code)
        assertEquals("Fixture 余额不足，已停止。充值后可继续。", failure.sentence)
        assertEquals("Fixture 余额不足，已停止。充值后可继续。（model_quota_exhausted）", failure.display)
    }
}
