package com.mindtravel.reduction.plugin.standard.cards.tools

import com.mindtravel.reduction.runtime.api.workflow.WorkspacePermission

import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.WorkspaceCardPolicy
import com.mindtravel.reduction.runtime.api.card.CardAction
import com.mindtravel.reduction.runtime.api.card.CardEffect
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.permissions.WorkspaceDirectoryGrants
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import com.mindtravel.reduction.runtime.permissions.WorkspaceSourceMounts
import com.mindtravel.reduction.runtime.platform.PlatformPaths
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * A caller may hand the card write rule a folder prefix. Writes (including moves in either
 * direction) must fall inside it; reads are never limited. No prefix keeps today's behaviour.
 */
class CardWritePrefixTest {
    private val inside = "工作/报告"
    private val nested = "工作/报告/九月"
    private val prefixItself = "工作"
    private val namePrefixOnly = "工作区/x"
    private val outside = "别处/卡"

    private fun policy(prefix: String?, grant: WorkspaceGrant = WorkspaceGrant(
        card = setOf("read", "edit", "deliver", "export")
    )): WorkspaceCardPolicy {
        val root = Files.createTempDirectory("card-write-prefix-").toFile()
        val settings = object : WorkspaceDirectoryGrants {
            override val agentDirectories = listOf(AgentDirectory(root.path, WorkspacePermission.WRITE, projectId = "personal"))
        }
        val mounts = object : WorkspaceSourceMounts {
            override fun folderNames() = listOf("mount")
            override fun resolve(folder: String, relative: String, settings: WorkspaceDirectoryGrants) = File(root, relative)
        }
        return WorkspaceCardPolicy(PlatformPaths { File(it) }, "personal", root, { settings }, mounts, emptyList(), { grant }, prefix)
    }

    private fun assertRefused(block: () -> Unit) {
        try {
            block()
            fail("目录外的写入没有被拒绝")
        } catch (problem: ToolProblem) {
            assertEquals("permission", problem.code)
            assertTrue("拒绝信息没有说明目录范围：${problem.message}", problem.message.orEmpty().contains("授权目录"))
        }
    }

    @Test fun writesInsideThePrefixSucceedForEveryWriteKind() {
        val policy = policy(prefixItself)
        for (action in CardAction.entries.filter { it.effect == CardEffect.EDIT }) {
            assertTrue("${action.field} 在目录内被误判为不可写", policy.canEdit(nested))
            policy.requireEdit(nested)
        }
        policy.requireEdit(prefixItself)
        policy.requireEdit(inside)
    }

    @Test fun everyWriteKindIsRefusedOutsideThePrefix() {
        val policy = policy(prefixItself)
        for (action in CardAction.entries.filter { it.effect == CardEffect.EDIT }) {
            assertFalse("${action.field} 在目录外仍可写", policy.canEdit(outside))
            assertRefused { policy.requireEdit(outside) }
        }
    }

    @Test fun structuralWritesAreRefusedOutsideThePrefix() {
        val policy = policy(prefixItself)
        assertRefused { policy.check(JSONObject().put("card", outside).put("do", JSONObject().put("create", "body")), outside) }
        assertRefused { policy.check(JSONObject().put("card", outside).put("do", JSONObject().put("replace", "body").put("revision", "r")), outside) }
        assertRefused { policy.check(JSONObject().put("card", outside).put("do", JSONObject().put("import", "a.md").put("source", "mount")), outside) }
        assertRefused { policy.check(JSONObject().put("card", outside).put("do", JSONObject().put("importMarkdown", "a.md").put("source", "mount")), outside) }
        assertRefused { policy.check(JSONObject().put("card", inside).put("do", JSONObject().put("moveFolder", outside)), inside) }
        assertRefused { policy.check(JSONObject().put("card", outside).put("do", JSONObject().put("action", "card.delete").put("revision", "r")), outside) }
        assertRefused { policy.check(JSONObject().put("card", outside).put("do", JSONObject().put("action", "table.cells.replace").put("tableRef", "t").put("changes", JSONArray()).put("revision", "r")), outside) }
        assertRefused { policy.check(JSONObject().put("card", outside).put("do", JSONObject().put("action", "attachment.delete").put("id", "a").put("revision", "r")), outside) }
    }

    @Test fun aMoveIsRefusedWhenEitherSideLeavesThePrefix() {
        val policy = policy(prefixItself)
        // Source inside, destination outside: the source passes, the destination is refused.
        policy.requireEdit(inside)
        assertRefused { policy.requireEdit(outside) }
        // Source outside, destination inside: the source is refused.
        assertRefused { policy.check(JSONObject().put("card", outside).put("do", JSONObject().put("action", "card.move").put("to", nested).put("revision", "r")), outside) }
        policy.requireEdit(nested)
    }

    @Test fun noPrefixKeepsThePreviousWriteScope() {
        val policy = policy(prefix = null)
        policy.requireEdit(outside)
        policy.requireEdit(inside)
        assertTrue(policy.canEdit(outside))
        policy.check(JSONObject().put("card", outside).put("do", JSONObject().put("create", "body")), outside)
    }

    @Test fun aNamePrefixIsNotAFolderBoundary() {
        val policy = policy(prefixItself)
        policy.requireEdit(inside)
        policy.requireEdit("工作/其它")
        try {
            policy.requireEdit(namePrefixOnly)
            fail("“$namePrefixOnly”被误当作目录前缀“$prefixItself”内的卡片")
        } catch (problem: ToolProblem) {
            assertEquals("permission", problem.code)
        }
        // A trailing slash names the same folder.
        policy(prefix = "工作/").requireEdit(inside)
    }

    @Test fun readsAndDeliveriesStayOutsideThePrefixRule() {
        val policy = policy(prefixItself)
        policy.requireRead(outside)
        policy.requireDelivery(outside)
        policy.check(JSONObject().put("card", outside).put("do", JSONObject().put("source", true)))
        policy.check(JSONObject().put("card", outside).put("do", JSONObject().put("deliver", true)))
    }
}
