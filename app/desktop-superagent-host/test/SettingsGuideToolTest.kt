package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.runtime.loading.tool.CapabilityProvider
import com.mindtravel.reduction.runtime.loading.tool.CapabilityRisk
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** The one read-only guide tool opens and locates Settings without signing in or editing anything. */
class SettingsGuideToolTest {
    @Test fun declaresReadOnlyRoleAndChineseModelGuidance() {
        val tool = SettingsGuideTool { true }
        assertEquals("open_settings", tool.spec.name)
        assertEquals(CapabilityRisk.READ, tool.metadata.risk)
        assertEquals(CapabilityProvider.WORKSPACE, tool.metadata.provider)
        assertTrue(tool.spec.description.contains("连接账号"))
        assertTrue(tool.spec.description.contains("不会替用户登录"))
        assertTrue(tool.spec.description.contains("不会填写密钥"))
        assertEquals(listOf("target"), tool.spec.parameters.map { it.name })
        assertFalse(tool.spec.parameters.single().required)
    }

    @Test fun opensTheRequestedRowAndTheWholeBlockWithoutChangingAnythingElse() {
        val targets = mutableListOf<String>()
        val tool = SettingsGuideTool { target -> targets += target; true }
        val reply = tool.execute("""{"target":" Outlook 邮件 ","summary":"带路"}""")
        assertEquals(listOf("Outlook 邮件"), targets)
        assertTrue(reply.contains("Outlook 邮件"))
        assertTrue(reply.contains("没有替用户登录"))
        val block = tool.execute("""{}""")
        assertEquals(listOf("Outlook 邮件", ""), targets)
        assertTrue(block.contains("连接账号"))
        assertEquals("打开设置并定位到「Outlook 邮件」", tool.describe("""{"target":"Outlook 邮件"}"""))
        assertEquals("打开设置的「连接账号」", tool.describe("""{}"""))
    }

    @Test fun reportsSavingInsteadOfClaimingSettingsOpened() {
        val targets = mutableListOf<String>()
        val tool = SettingsGuideTool { target -> targets += target; false }
        val reply = tool.execute("""{"target":"Outlook 邮件"}""")
        assertEquals(listOf("Outlook 邮件"), targets)
        assertTrue(reply.contains("设置正在保存，没能打开，请稍后再试"))
        assertFalse(reply.contains("已打开设置"))
    }

    @Test fun refusesNonTextOrOversizedTargetsBeforeOpeningSettings() {
        val targets = mutableListOf<String>()
        val tool = SettingsGuideTool { target -> targets += target; true }
        assertThrows(ToolProblem::class.java) { tool.execute("""{"target":3}""") }
        assertThrows(ToolProblem::class.java) { tool.execute("""{"target":"${"a".repeat(81)}"}""") }
        assertThrows(ToolProblem::class.java) { tool.execute("not json") }
        assertTrue(targets.isEmpty())
    }
}
