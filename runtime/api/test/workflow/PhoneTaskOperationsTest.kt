package com.mindtravel.reduction.runtime.api.workflow

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Both sides read one table. These assertions pin the current cross-side relation so a future
 * one-sided edit to the phone's send list or the desktop's dispatch lists fails here.
 */
class PhoneTaskOperationsTest {
    @Test fun theDesktopAcceptsEveryOperationThePhoneSends() {
        assertEquals(
            "The phone may send an operation the desktop does not accept: " +
                (PhoneTaskOperations.phoneSends - PhoneTaskOperations.desktopAccepts),
            emptySet<String>(),
            PhoneTaskOperations.phoneSends - PhoneTaskOperations.desktopAccepts
        )
    }

    @Test fun theCurrentDesktopOnlyDifferenceIsUnchanged() {
        assertEquals(
            "The desktop and phone operation lists drifted apart. Keep each side's current set " +
                "until both sides change, then update this expectation and the report.",
            setOf("workspaces", "list", "receipt", "report", "read-result",
                "chief-question-scope", "register-question"),
            PhoneTaskOperations.desktopAccepts - PhoneTaskOperations.phoneSends
        )
    }

    @Test fun dedicatedPhoneCallsAreAlsoAcceptedByTheDesktop() {
        assertEquals(
            emptySet<String>(),
            PhoneTaskOperations.phoneDedicated - PhoneTaskOperations.desktopAccepts
        )
    }

    @Test fun everyDispatchSetAgreesWithItsReadOrControlKind() {
        for (operation in PhoneTaskOperations.operations) {
            if (operation.desktopRead || operation.desktopFallbackRead)
                assertEquals(operation.name, PhoneTaskOperations.Kind.READ, operation.kind)
            if (operation.desktopControl || operation.desktopSpecialControl)
                assertEquals(operation.name, PhoneTaskOperations.Kind.CONTROL, operation.kind)
        }
        assertTrue(PhoneTaskOperations.desktopRead.isNotEmpty())
        assertTrue(PhoneTaskOperations.desktopControl.isNotEmpty())
    }
}
