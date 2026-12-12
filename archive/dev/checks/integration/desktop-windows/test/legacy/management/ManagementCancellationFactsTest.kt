package com.mindtravel.reduction.checks.desktopwindows.legacy.management

import com.mindtravel.reduction.plugin.harness.legacy.host.staff.CallDisposition
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.WorkspaceActor
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.json
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

/**
 * Complementary CN coverage for CN02/CN05/CN07/CN09/CN10/CN11 and CM08/CM09 using the real
 * tickets.sqlite3 outbox and owner receipts. The sealed ChiefCancellationNotificationTest
 * remains the required CN03/CN04/CN06/CN12 suite and is not modified or replaced.
 */
class ManagementCancellationFactsTest {
    @Test fun cn02OwnerReturnAfterRequestPublishesStoppedWithUnknownEffect() {
        ManagementFixture("cn02").use { f ->
            val target = f.target("cn02-turn", "cn02-origin")
            val ticket = f.submit("cn02 owner", target = target)
            f.addWorker(ticket)
            val epoch = f.claim()
            val call = UUID.randomUUID().toString()
            assertEquals(CallDisposition.EXECUTE, f.store.startCall(call, ticket, "worker", epoch, 1,
                WorkspaceActor.STAFF, "fixture_write", "hash-$call", "slot-$call", "op-$call", true))

            val waiting = f.store.requestCancellation(ticket) {}
            assertFalse("CM08: requesting a stop cannot prove the workload stopped", waiting.getBoolean("stopped"))
            assertEquals("已请求停止，尚未确认停止完成。", f.pendingNotifications(target).single().getString("summary"))

            f.store.finishCall(call, "failed", "interrupted", JSONArray(), false, null, "no business receipt")
            val returned = f.store.executionReturned(ticket, epoch, cleanupComplete = true)
            assertTrue(returned.getBoolean("stopped"))
            assertFalse("CM08: a missing operation receipt leaves the effect unknown", returned.getBoolean("effectKnown"))

            val cancellation = f.store.detail(ticket).getJSONObject("cancellation")
            assertTrue(cancellation.getBoolean("stopped"))
            assertFalse(cancellation.getBoolean("effectKnown"))
            assertEquals("cancelled", f.store.detail(ticket).getString("status"))
            f.reopen()
            val notice = f.pendingNotifications(target).single()
            assertEquals("CN02: stopped-but-unknown must publish the effect-pending notice",
                "执行已停止，已有操作的结果仍待核对。", notice.getString("summary"))
            assertEquals(2L, f.ticketCount("chief_notification_delivery"))
        }
    }

    @Test fun cn05AndCn09AcknowledgeOnlyTheCurrentWaitingVersionAcrossRestart() {
        ManagementFixture("cn09").use { f ->
            val target = f.target("cn09-turn", "cn09-origin")
            val ticket = f.submit("cn09 owner", target = target)
            val observation = f.store.requestCancellation(ticket) {}
            val notice = f.pendingNotifications(target).single()
            assertTrue(f.acknowledge(target, notice))
            assertEquals(0, f.pendingNotifications(target).length())
            f.reopen()
            assertEquals("CN09: an acknowledged waiting notice must stay acknowledged after restart", 0,
                f.pendingNotifications(target).length())
            val repeated = f.store.requestCancellation(ticket) {}
            assertTrue("CN10: the same cancellation request reuses the persisted observation", observation.similar(repeated))
            assertEquals(0, f.pendingNotifications(target).length())
            assertEquals(1L, f.ticketCount("chief_notification_delivery"))
        }
    }

    @Test fun cn07AcknowledgesTheEffectPendingNoticeAndRepeatedReturnKeepsItConsumed() {
        ManagementFixture("cn07").use { f ->
            val target = f.target("cn07-turn", "cn07-origin")
            val ticket = f.submit("cn07 owner", target = target)
            f.addWorker(ticket)
            val epoch = f.claim()
            val call = UUID.randomUUID().toString()
            f.store.startCall(call, ticket, "worker", epoch, 1, WorkspaceActor.STAFF,
                "fixture_write", "hash-$call", "slot-$call", "op-$call", true)
            f.store.requestCancellation(ticket) {}
            f.store.finishCall(call, "failed", "interrupted", JSONArray(), false, null, "no receipt")
            f.store.executionReturned(ticket, epoch)

            val unknown = f.pendingNotifications(target).single()
            assertEquals("执行已停止，已有操作的结果仍待核对。", unknown.getString("summary"))
            assertTrue(f.acknowledge(target, unknown))
            f.reopen()
            assertEquals(0, f.pendingNotifications(target).length())
            f.store.executionReturned(ticket, epoch)
            assertEquals("CN11: duplicate execution return must not publish again", 0, f.pendingNotifications(target).length())
            assertEquals(2L, f.ticketCount("chief_notification_delivery"))
        }
    }

    @Test fun cn10AndCn11DuplicateRequestsAndReturnsReuseOneObservation() {
        ManagementFixture("cn10").use { f ->
            val target = f.target("cn10-turn", "cn10-origin")
            val ticket = f.submit("cn10 owner", target = target)
            f.addWorker(ticket)
            val epoch = f.claim()
            val call = UUID.randomUUID().toString()
            f.store.startCall(call, ticket, "worker", epoch, 1, WorkspaceActor.STAFF,
                "fixture_write", "hash-$call", "slot-$call", "op-$call", true)
            val firstRequest = f.store.requestCancellation(ticket) {}
            val firstNotice = f.pendingNotifications(target).single()
            val secondRequest = f.store.requestCancellation(ticket) {}
            assertTrue("CN10: the same cancellation request must reuse its observation", firstRequest.similar(secondRequest))
            assertEquals(firstNotice.getString("id"), f.pendingNotifications(target).single().getString("id"))

            f.store.finishCall(call, "failed", "interrupted", JSONArray(), false, null, "no receipt")
            val firstReturn = f.store.executionReturned(ticket, epoch)
            val secondReturn = f.store.executionReturned(ticket, epoch)
            assertTrue("CN11: repeated owner return must reuse the persisted observation", firstReturn.similar(secondReturn))
            val unknown = f.pendingNotifications(target).single()
            assertNotEquals("CN02: new stop facts replace the waiting revision", firstNotice.getString("revision"),
                unknown.getString("revision"))
            assertEquals(2L, f.ticketCount("chief_notification_delivery"))
            assertNotNull(f.store.detail(ticket).getJSONObject("cancellation").opt("observedAt"))
        }
    }

    @Test fun cm08LocalExecutorEndIsNotAWorkloadStopForShellCalls() {
        ManagementFixture("cm08").use { f ->
            val target = f.target("cm08-turn", "cm08-origin")
            val ticket = f.submit("cm08 shell owner", target = target)
            f.addWorker(ticket)
            val epoch = f.claim()
            val call = UUID.randomUUID().toString()
            f.store.startCall(call, ticket, "worker", epoch, 1, WorkspaceActor.STAFF,
                "shell", "hash-$call", "slot-$call", "op-$call", true)
            f.store.finishCall(call, "ok", null, JSONArray().put(JSONObject().put("exitCode", 0)),
                authorizedAtReturn = true, diagnostic = null, resultText = "local executor closed")
            f.store.requestCancellation(ticket) {}
            val returned = f.store.executionReturned(ticket, epoch)

            assertTrue(returned.getBoolean("localExecutionEnded"))
            assertFalse("CM08: a closed local executor must not prove a Shell workload tree stopped",
                returned.getBoolean("stopped"))
            val cancellation = f.store.detail(ticket).getJSONObject("cancellation")
            assertFalse(cancellation.getBoolean("stopped"))
            assertEquals("CM08: the UI must keep waiting for workload-stop evidence",
                "已请求停止，尚未确认停止完成。", f.pendingNotifications(target).single().getString("summary"))
            assertFalse(cancellation.getJSONObject("evidence").getBoolean("workloadStopObserved"))
        }
    }

    @Test fun cm09LateWaitingAckDoesNotConsumeTheNewerUnknownNotice() {
        ManagementFixture("cm09").use { f ->
            val target = f.target("cm09-turn", "cm09-origin")
            val ticket = f.submit("cm09 owner", target = target)
            f.addWorker(ticket)
            val epoch = f.claim()
            val call = UUID.randomUUID().toString()
            f.store.startCall(call, ticket, "worker", epoch, 1, WorkspaceActor.STAFF,
                "fixture_write", "hash-$call", "slot-$call", "op-$call", true)
            f.store.requestCancellation(ticket) {}
            val waiting = f.pendingNotifications(target).single()
            f.store.finishCall(call, "failed", "interrupted", JSONArray(), false, null, "no receipt")
            f.store.executionReturned(ticket, epoch)
            f.reopen()
            val unknown = f.pendingNotifications(target).single()
            assertNotEquals(waiting.getString("revision"), unknown.getString("revision"))

            assertTrue("CM09: a late ACK for the superseded waiting revision is accepted", f.acknowledge(target, waiting))
            assertEquals("CM09: the late ACK must not consume the newer unknown-effect notice", unknown.getString("id"),
                f.pendingNotifications(target).single().getString("id"))
            assertTrue(f.acknowledge(target, unknown))
            assertEquals(0, f.pendingNotifications(target).length())
            assertEquals(2L, f.ticketCount("chief_notification"))
            assertEquals(2L, f.ticketCount("chief_notification_delivery"))
        }
    }

    private fun JSONArray.single(): JSONObject {
        assertEquals("Expected exactly one notification: $this", 1, length())
        return getJSONObject(0)
    }
}
