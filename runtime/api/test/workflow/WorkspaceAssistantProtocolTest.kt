package com.mindtravel.reduction.runtime.api.workflow

import org.junit.Assert.assertEquals
import org.junit.Test

/** The declared workspace tool shape must change together with its protocol version. */
class WorkspaceAssistantProtocolTest {
    @Test fun declaredShapeMatchesThePinnedDigest() {
        assertEquals(
            "The paired phone workspace tool shape changed. Bump WorkspaceAssistantProtocol.PROTOCOL " +
                "(currently ${WorkspaceAssistantProtocol.PROTOCOL}) and update SHAPE_DIGEST in " +
                "runtime/api/src/workflow/WorkspaceAssistantProtocol.kt, then update " +
                "docs/app/desktop-host/phone-workspace-protocol.md.",
            WorkspaceAssistantProtocol.SHAPE_DIGEST,
            WorkspaceAssistantProtocol.shapeDigest()
        )
    }
}
