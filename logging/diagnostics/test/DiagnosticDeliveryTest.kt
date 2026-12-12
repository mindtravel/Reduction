package com.mindtravel.reduction.logging.diagnostics

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class DiagnosticDeliveryTest {
    @get:Rule val temporary = TemporaryFolder()
    private inner class Fixture(private val source: String? = "desktop", private val modelExpected: Boolean = false) : AutoCloseable {
        private val folder = temporary.newFolder()
        val log = DiagnosticLog(File(folder, "diagnostics"), "delivery-fixture", freeSpace = { Long.MAX_VALUE })
        private val business = File(folder, "business-receipts.json").apply { writeText("{}") }
        val root = log.context("origin-1", "conversation", JSONObject().put("conversationId", "conversation-1").put("originMessageId", "origin-1").put("inputAttemptId", "input-attempt-1").putOpt("notificationSource", source))
        init {
            root.event("trace.started", JSONObject().put("profile", "text_chat").put("profileVersion", 2)
                .put("conditions", JSONObject().put("uiSubscribed", false).put("remoteExpected", false).put("modelExpected", modelExpected)))
            root.event("conversation.input.submitted", JSONObject().put("raw", "fixture input").put("shown", "fixture input").put("attachments", JSONArray()))
            commit(root, "conversation.input.persisted", JSONObject().put("messageId", "origin-1").put("text", "fixture input").put("attachments", JSONArray()))
        }
        private fun targetRefs(id: String, target: String = "desktop", recipient: String = "desktop") = JSONObject()
            .put("deliveryId", id).put("targetSource", target).put("recipientSource", recipient).put("subscriptionId", "subscription-$target").put("ticket", "ticket-1")
        fun target(id: String, target: String = "desktop", recipient: String = "desktop") = root.child("notification", targetRefs(id, target, recipient))
        fun commit(context: DiagnosticContext, type: String, data: JSONObject, outcome: String = "ok"): JSONObject {
            val prepared = context.prepare(type, data, outcome)
            val receipts = JSONObject(business.readText())
            receipts.put(prepared.getString("eventId"), JSONObject().put("eventType", type).put("dataRef", prepared.getJSONObject("dataRef"))
                .put("businessRefs", prepared.getJSONObject("businessRefs")).put("record", prepared).put("businessState", data))
            business.writeText(receipts.toString())
            return requireNotNull(log.publish(prepared))
        }
        fun publish(id: String, target: String = "desktop", originAt: Long = 1) {
            val context = this.target(id, target, target)
            commit(context, "notification.subscription.bound", JSONObject().put("subscriptionId", "subscription-$target").put("targetSource", target)
                .put("originMessageId", "origin-1").put("originAt", originAt).put("turnId", "turn-1"))
            commit(context, "notification.published", JSONObject().put("messageId", "notification-event-$id").put("originAt", originAt))
        }
        fun deliver(id: String, target: String = "desktop", recipient: String = "desktop", ack: Boolean = true) {
            val context = this.target(id, target, recipient)
            context.event("notification.received", JSONObject().put("id", id).put("targetSource", target).put("recipientSource", recipient))
            commit(context, "conversation.delivery.persisted", JSONObject().put("messageId", "workspace-result-$id").put("content", "result for $id").put("at", 3))
            if (ack) acknowledge(id, target, recipient)
        }
        fun acknowledge(id: String, target: String, recipient: String) = commit(this.target(id, target, recipient),
            if (target == recipient) "notification.acknowledged" else "notification.mirror.acknowledged", JSONObject().put("acknowledged", true))
        fun supersede(id: String, next: String, authoritative: Boolean = true) {
            val context = target(id); val data = JSONObject().put("reason", "superseded").put("successorDeliveryId", next).put("subscriptionId", "subscription-desktop")
            if (authoritative) commit(context, "notification.closed", data) else context.event("notification.closed", data, "ok")
        }
        fun clear(id: String) = commit(target(id), "notification.closed", JSONObject().put("reason", "cleared").put("originAt", 1).put("clearedAt", 10))
        fun replaceMirror(old: String, next: String) = commit(target(old, "phone/fixture", "desktop"), "notification.mirror.closed",
            JSONObject().put("reason", "mirror_replaced").put("successorDeliveryId", next).put("subscriptionId", "subscription-phone/fixture")
                .put("ownerSubscriptionId", "subscription-desktop").put("originAt", 1))
        fun reuse(id: String) {
            // This fixture observes report reuse directly; it does not perform an intermediate notification operation.
            val context = root.child("task.reuse", targetRefs(id).put("epoch", 1))
            val original = JSONObject().put("status", "done").put("summary", "previous committed report")
            commit(context, "task.reused", JSONObject().put("reportRevision", "report-revision-1").put("reportStatus", "done").put("reportPublishedAt", 1)
                .put("reportSourceSha256", DiagnosticRemoteEvidence.digest(original.toString().toByteArray())).put("reportEvidence", context.json(original))
                .put("sourceExecution", "referenced").put("originalTraceId", JSONObject.NULL).put("originalTraceStatus", "legacy_unverified").put("artifacts", JSONArray()), "referenced")
        }
        fun ordinaryReply() = commit(root, "conversation.reply.persisted", JSONObject().put("messageId", "ordinary-reply").put("content", "local deterministic reply").put("at", 2))
        fun readback(request: JSONObject): JSONObject {
            val saved = JSONObject(business.readText()).optJSONObject(request.getString("eventId"))
            fun identities(record: JSONObject) = JSONObject().apply { for (field in listOf("eventId", "eventType", "traceId", "spanId", "parentSpanId", "component", "businessRefs", "outcome")) put(field, record.opt(field) ?: JSONObject.NULL) }
            val matches = saved != null && saved.getString("eventType") == request.getString("eventType") &&
                saved.getJSONObject("dataRef").getString("sha256") == request.getJSONObject("dataRef").getString("sha256") &&
                saved.getJSONObject("businessRefs").similar(request.getJSONObject("businessRefs")) && identities(saved.getJSONObject("record")).similar(identities(request.getJSONObject("record")))
            return JSONObject().put("verified", matches).put("evidence", saved ?: JSONObject().put("reason", "business receipt absent"))
        }
        fun verify(): JSONObject = DiagnosticVerifier(log).verify("origin-1", ::readback)
        override fun close() = log.close()
    }

    @Test fun everyPublishedDeliveryRemainsRequiredEvenWhenOnlyOneWasReceived() {
        Fixture().use { fixture ->
            fixture.publish("A"); fixture.publish("B"); fixture.deliver("A")
            val partial = fixture.verify()
            assertFalse(partial.getBoolean("complete")); assertFalse(partial.getBoolean("notificationAcknowledged"))
            assertTrue(partial.getJSONArray("gaps").toString().contains("delivery_unclosed"))
            assertTrue(partial.getJSONArray("deliveryOutcomes").toString().contains("B"))
            fixture.deliver("B")
            assertTrue(fixture.verify().toString(2), fixture.verify().getBoolean("complete"))
        }
    }

    @Test fun supersededDeliveryNeedsAnAuthoritativeClosureAndItsPublishedSuccessor() {
        Fixture().use { fixture ->
            fixture.publish("A"); fixture.publish("B"); fixture.supersede("A", "B"); fixture.deliver("B")
            assertTrue(fixture.verify().toString(2), fixture.verify().getBoolean("complete"))
        }
        Fixture().use { fixture ->
            fixture.publish("A"); fixture.publish("B"); fixture.supersede("A", "B", authoritative = false); fixture.deliver("B")
            assertFalse(fixture.verify().getBoolean("complete"))
        }
        Fixture().use { fixture ->
            fixture.publish("A"); fixture.supersede("A", "never-published")
            assertFalse(fixture.verify().getBoolean("complete"))
        }
    }

    @Test fun anotherTargetsSubscriptionDoesNotRequireLocalDeliveryButMirrorAckCannotReplaceOwnerAck() {
        Fixture().use { fixture ->
            fixture.ordinaryReply(); fixture.publish("phone-only", "phone/fixture")
            assertTrue(fixture.verify().toString(2), fixture.verify().getBoolean("complete"))
        }
        Fixture().use { fixture ->
            fixture.publish("A"); fixture.deliver("A", ack = false); fixture.acknowledge("A", "desktop", "phone/fixture")
            assertFalse(fixture.verify().getBoolean("complete"))
            fixture.acknowledge("A", "desktop", "desktop")
            assertTrue(fixture.verify().toString(2), fixture.verify().getBoolean("complete"))
        }
    }

    @Test fun aVerifiedConversationClearCanCloseAnUndeliveredPublicationWithoutPretendingItWasRead() {
        Fixture().use { fixture ->
            fixture.publish("A"); fixture.clear("A")
            val report = fixture.verify()
            assertTrue(report.toString(2), report.getBoolean("complete"))
            assertFalse(report.getBoolean("notificationAcknowledged")); assertFalse(report.getBoolean("conversationPersisted"))
            assertEquals("cleared", report.getJSONArray("deliveryOutcomes").getJSONObject(0).getString("status"))
        }
    }

    @Test fun recipientScopeCanOnlyBeRecoveredFromOneVerifiedSubscriptionNotFromWhicheverArrivalExists() {
        Fixture(null).use { fixture ->
            fixture.publish("A"); fixture.publish("B"); fixture.deliver("A")
            assertEquals("desktop", fixture.verify().getString("notificationRecipientSource"))
            assertFalse(fixture.verify().getBoolean("complete"))
        }
        Fixture(null).use { fixture ->
            fixture.publish("A"); fixture.publish("other", "phone/fixture"); fixture.deliver("A")
            assertFalse(fixture.verify().getBoolean("complete"))
            assertTrue(fixture.verify().getJSONArray("gaps").toString().contains("notification_scope_unobserved"))
        }
    }

    @Test fun aSavedHandoffReplyCannotCompleteWhileOrchestratorNotificationIsStillAwaited() {
        for (fromTool in listOf(false, true)) Fixture().use { fixture ->
            fixture.ordinaryReply()
            if (!fromTool) fixture.root.event("chat.awaiting_chief", JSONObject().put("detail", "handoff recorded"))
            else {
                val tool = fixture.root.child("tool", JSONObject().put("executionCallId", "execution-1").put("tool", "delegate"))
                tool.event("tool.requested", JSONObject().put("name", "delegate").put("arguments", "{}"))
                tool.event("tool.authorization", JSONObject().put("scope", "dispatch").put("allowed", true).put("requestedArguments", "{}").put("effectiveArguments", "{}"))
                tool.event("tool.executing", JSONObject().put("name", "delegate").put("arguments", "{}").put("declaration", JSONObject()))
                tool.event("tool.returned", JSONObject().put("text", "handoff recorded").put("status", "SUCCEEDED").put("elapsedNs", 1)
                    .put("receipts", JSONArray()).put("awaitingNotification", true).put("notificationProject", "fixture"), "ok")
            }
            val report = fixture.verify()
            assertFalse(report.getBoolean("complete"))
            val checks = report.getJSONArray("checks")
            assertEquals("missing", (0 until checks.length()).map(checks::getJSONObject).single { it.optString("stage") == "delivery" }.getString("status"))
        }
    }

    @Test fun theSamePayloadDigestCannotAuthorizeChangedOriginTargetOrSpanHeaders() {
        Fixture().use { fixture ->
            fixture.publish("A"); fixture.deliver("A")
            assertTrue(fixture.verify().toString(2), fixture.verify().getBoolean("complete"))
            for (field in listOf("originMessageId", "targetSource", "spanId")) {
                val source = fixture.log.readTraceReport("origin-1")
                val events = source.getJSONArray("events")
                val publication = (0 until events.length()).map(events::getJSONObject).single { it.optString("eventType") == "notification.published" }
                if (field == "spanId") publication.put(field, "changed-span") else publication.getJSONObject("businessRefs").put(field, "changed-identity")
                publication.put("recordDigest", DiagnosticRemoteEvidence.digest(DiagnosticRemoteEvidence.canonical(JSONObject(publication.toString()).apply { remove("recordDigest") }).toByteArray()))
                val report = DiagnosticVerifier(fixture.log).verifySnapshot(source, fixture::readback)
                assertFalse(report.toString(2), report.getBoolean("complete"))
                assertTrue(report.getJSONArray("gaps").toString().contains("business_readback_unobserved"))
            }
        }
    }

    @Test fun aForgedEarlierOriginCannotUseARealClearCutoffToCloseANewerPublication() {
        Fixture().use { fixture ->
            fixture.publish("newer", originAt = 100)
            fixture.clear("newer")
            val report = fixture.verify()
            assertFalse(report.getBoolean("complete"))
            assertEquals("missing", report.getJSONArray("deliveryOutcomes").getJSONObject(0).getString("status"))
        }
    }

    @Test fun replacingAMirrorRequiresTheNewOwnerDeliveryAndNeverAcknowledgesTheOriginalOwner() {
        Fixture().use { fixture ->
            fixture.publish("old-mirror", "phone/fixture"); fixture.deliver("old-mirror", "phone/fixture", "desktop", ack = false)
            fixture.publish("new-owner"); fixture.replaceMirror("old-mirror", "new-owner")
            assertFalse(fixture.verify().getBoolean("complete"))
            fixture.deliver("new-owner")
            assertTrue(fixture.verify().toString(2), fixture.verify().getBoolean("complete"))
        }
        Fixture("phone/fixture").use { fixture ->
            fixture.publish("old-mirror", "phone/fixture"); fixture.publish("new-owner"); fixture.replaceMirror("old-mirror", "new-owner")
            fixture.acknowledge("new-owner", "desktop", "desktop")
            val report = fixture.verify()
            assertFalse(report.getBoolean("complete"))
            assertFalse(report.getBoolean("notificationAcknowledged"))
        }
    }

    @Test fun theLatestDoneTaskCannotHideAnotherQueuedOrFailedTask() {
        for (other in listOf("queued", "failed")) Fixture().use { fixture ->
            fixture.ordinaryReply()
            val first = fixture.root.child("task", JSONObject().put("ticket", "task-a").put("epoch", 1))
            val second = fixture.root.child("task", JSONObject().put("ticket", "task-b").put("epoch", 1))
            first.event("task.accepted"); second.event("task.accepted")
            fixture.commit(second, "task.state.persisted", JSONObject().put("status", other))
            fixture.commit(first, "task.state.persisted", JSONObject().put("status", "done"))
            val report = fixture.verify()
            assertEquals("mixed", report.getString("businessOutcome"))
            val tasks = report.getJSONArray("taskOutcomes")
            assertEquals(other, (0 until tasks.length()).map(tasks::getJSONObject).single { it.getString("ticket") == "task-b" }.getString("status"))
        }
    }

    @Test fun reusedReportClosesCurrentDeliveryWithoutClaimingNewExecutionOrExcusingExpectedModelWork() {
        Fixture().use { fixture ->
            fixture.publish("cached"); fixture.reuse("cached"); fixture.deliver("cached")
            val report = fixture.verify()
            assertTrue(report.toString(2), report.getBoolean("complete"))
            assertEquals("referenced", report.getJSONArray("taskOutcomes").getJSONObject(0).getString("execution"))
        }
        Fixture(modelExpected = true).use { fixture ->
            fixture.publish("cached"); fixture.reuse("cached"); fixture.deliver("cached")
            val report = fixture.verify()
            assertFalse(report.getBoolean("complete"))
            assertTrue(report.getJSONArray("gaps").toString().contains("model_plan_missing"))
        }
    }
}
