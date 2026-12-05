package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.app.desktopsuperagent.superagent.WorkspaceRequestGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WorkspaceRequestGuardTest {
    @Test fun aWorkspaceCannotSendARequestToItself() {
        WorkspaceRequestGuard.requireOtherWorkspace("demo", "personal")
        val failure = runCatching { WorkspaceRequestGuard.requireOtherWorkspace("demo", "demo") }.exceptionOrNull()
        assertEquals("工作区不能把工作交给自己", failure?.message)
    }

    @Test fun personalIsAnOrdinaryTargetForAnotherWorkspace() {
        assertNull(runCatching { WorkspaceRequestGuard.requireOtherWorkspace("demo", "personal") }.exceptionOrNull())
        assertNull(runCatching { WorkspaceRequestGuard.requireOtherWorkspace("personal", "demo") }.exceptionOrNull())
    }
}
