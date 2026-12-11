package com.mindtravel.reduction.checks.application.core.settings

import com.mindtravel.reduction.runtime.api.io.UserFileUnreadable
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrantSource

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WorkspaceGrantSourceTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun cardPermissionsExposeOnlyEffectiveActionsAndExactNames() {
        val title = "实验室/报销/硬盘报销核对"
        val grant = WorkspaceGrant(personal = true, card = setOf("read", "deliver", "edit"),
            cardNames = setOf(title))
        val described = grant.cardPermissions()
        assertEquals(setOf("read", "deliver", "edit"), described.getJSONArray("card").toList().toSet())
        assertEquals(listOf(title), described.getJSONArray("cardNames").toList())
        assertEquals("personal", described.getString("library"))
        assertFalse(described.has("usePersonalCards"))
        assertTrue(grant.permits("edit", title))
        assertFalse(grant.permits("edit", "报销状态核对卡"))
        assertFalse(grant.permits("edit", "$title/另一张"))
        assertEquals(0, grant.copy(denyTools = setOf("card")).cardPermissions().getJSONArray("card").length())

        val unassigned = WorkspaceGrant().cardPermissions()
        assertEquals(0, unassigned.getJSONArray("card").length())
        assertTrue(unassigned.isNull("cardNames"))
        assertFalse(unassigned.has("usePersonalCards"))
        assertEquals("personal", unassigned.getString("library"))
        assertEquals(0, grant.copy(cardNames = emptySet()).cardPermissions().getJSONArray("cardNames").length())
    }

    @Test fun reloadsGrantChangesRefusesInvalidFilesAndFallsBackToBundledWhenMissing() {
        val assignments = temporary.newFile("workspace-access.json")
        val policy = JSONObject().put("fixture", JSONObject().put("card", JSONArray(listOf("read"))))
        assignments.writeText(policy.toString())
        val source = WorkspaceGrantSource(assignments, emptyMap())
        val title = "实验室/原单"
        assertTrue(source.forProject("fixture").permits("read", title))

        policy.getJSONObject("fixture").put("denyTools", JSONArray(listOf("card")))
        assignments.writeText(policy.toString())
        assertFalse(source.forProject("fixture").permits("read", title))

        assignments.writeText("invalid")
        val invalid = runCatching { source.forProject("fixture") }
        assertTrue(invalid.exceptionOrNull() is UserFileUnreadable)
        assertTrue(assignments.delete())
        assertEquals(WorkspaceGrant(), source.forProject("fixture"))
    }
}
