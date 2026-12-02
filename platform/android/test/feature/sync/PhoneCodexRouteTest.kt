package com.mindtravel.reduction.platform.android.feature.sync

import com.mindtravel.reduction.platform.android.sync.PhoneBackendEndpoint
import com.mindtravel.reduction.platform.android.sync.PhoneBackendRoute
import com.mindtravel.reduction.platform.android.sync.PhoneWorkspaceControl
import com.mindtravel.reduction.logging.runtimeadapter.span

import com.mindtravel.reduction.runtime.api.ApiException
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.runtime.api.pc.PcGateway
import com.mindtravel.reduction.runtime.api.pc.PcInfo
import com.mindtravel.reduction.runtime.api.pc.PcProfile
import com.mindtravel.reduction.runtime.api.materials.BlobHash
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.sync.SealedPersonalExchange
import com.mindtravel.reduction.runtime.api.model.ModelTransportResponse
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PhoneCodexRouteTest {
    @get:Rule val temporary = TemporaryFolder()

    private class Fixture(folder: File, user: String = "ordinary", paired: Boolean = true) : PcGateway {
        val profile = PcProfile("host.fixture",22,user)
        val desktop = SealedPersonalExchange(PersonalStore(JdbcLedger(File(folder,"desktop.sqlite3"))))
        private val client = SealedPersonalExchange(PersonalStore(JdbcLedger(File(folder,"phone.sqlite3"))))
        private val phone = BlobHash.of(publicKey().toByteArray()).value
        private val health = desktop.health()
        val controller = PhoneWorkspaceControl(client,this,{ profile },File(folder,"questions"),{ true },{}, closeTimeoutMs = 100)
        var directMatches = true
        var windowsMatches = false
        var state = "modern"
        var apiReply: ((JSONObject) -> JSONObject)? = null
        var taskReply: ((JSONObject) -> JSONObject)? = null
        var loseApiRead = false
        var failRead = false
        var readError = "connection interrupted"
        var beforeTransport: ((String, CancelSignal?) -> Unit)? = null
        val probes = mutableListOf<String>()
        val sealedCalls = mutableListOf<Pair<String,String>>()
        val sealedPackets = mutableListOf<JSONObject>()
        val legacyCalls = mutableListOf<String>()
        init {
            if (paired) {
                val reply = desktop.pairDirect(JSONObject().put("phone",phone).put("library",health.getString("library")))
                client.saveDirectPairing(reply,com.mindtravel.reduction.data.storage.library.LibraryId(health.getString("library")),phone){ true }
            }
        }
        fun call() = controller.codexResponse(profile,"{\"model\":\"gpt-6.2-astra\"}".toByteArray(),CancelSignal()).body
        override fun sendToPinnedHost(profile: PcProfile,hostKey: String,command: String,input: ByteArray,cancellation: CancelSignal?): String {
            beforeTransport?.invoke(command, cancellation)
            check(this.profile == profile && hostKey == "fixture-pinned")
            cancellation?.ensureActive()
            if (command.endsWith("/personal/health")) {
                check(input.isEmpty());probes += command
                val match = if (command == windowsEndpoint.command(PhoneBackendRoute.HEALTH)) windowsMatches
                else {
                    check(command == PhoneBackendEndpoint.configured.command(PhoneBackendRoute.HEALTH))
                    directMatches
                }
                return if (match) health.toString() else JSONObject(health.toString()).put("library","different-library").toString()
            }
            if (command.contains("/model/codex/responses")) {
                legacyCalls += command
                check(JSONObject(String(input)).getString("model") == "gpt-6.2-astra")
                return "legacy-response"
            }
            check(command.endsWith("/control/exchange"))
            val result = desktop.acceptControl(JSONObject(String(input))) { _,packet ->
                val op=packet.getString("operation");sealedCalls += op to command
                sealedPackets += JSONObject(packet.toString())
                val response = JSONObject().put("protocol","workspace-control-v1")
                when {
                    op.startsWith("api-") -> response.put("value",requireNotNull(apiReply)(packet))
                    op == "catalog" -> response.put("value",when (state) {
                        "ready" -> JSONObject().put("extensionScope", "fixture-extensions")
                            .put("workspaceProtocol","superagent-assistant-v1").put("workspaceTools",org.json.JSONArray()).put("authorizationScope","fixture-authorization")
                            .put("extensions", org.json.JSONArray()).put("assistantQuestionScope", "fixture-questions")
                            .put("apiModels", JSONObject())
                        "ready-malformed" -> JSONObject().put("extensionScope", 42)
                            .put("workspaceProtocol","superagent-assistant-v1").put("workspaceTools",org.json.JSONArray()).put("authorizationScope","fixture-authorization")
                            .put("extensions", org.json.JSONArray()).put("assistantQuestionScope", "fixture-questions")
                        "old" -> JSONObject().put("scope","fixture-bound-scope").put("tool",JSONObject().put("name","delegate_task"))
                        "disabled" -> JSONObject().put("scope","fixture-bound-scope").put("tool",JSONObject()).put("codexModels",false)
                        else -> JSONObject()
                    })
                    state == "revoked" -> response.put("error","请在电脑的手机委派授权中授权这台手机")
                    state == "explicit-denial" -> response.put("error","电脑端暂未启用 Codex 转发")
                    state != "modern" -> response.put("error","缺少手机话轮标识")
                    op == "notifications" -> response.put("value",org.json.JSONArray()).put("apiModels",JSONObject()
                        .put("assistant",JSONObject().put("profile","dsh").put("model","fixture")))
                    op == "task" -> response.put("value",requireNotNull(taskReply)(packet))
                    op == "codex-start" -> {
                        check(packet.getJSONObject("request").getString("model")=="gpt-6.2-astra");response.put("value",JSONObject().put("responseFormat",ModelTransportResponse.FORMAT))
                    }
                    op == "codex-read" && failRead -> response.put("value",JSONObject().put("delta","").put("error",readError).put("retryable",false))
                    op == "codex-read" -> response.put("value",JSONObject().put("delta","").put("result",ModelTransportResponse(200, body="sealed-response").toJson().toString()))
                    op == "codex-close" -> response.put("value",JSONObject())
                    else -> error("Unexpected control operation $op")
                }
            }
            if (loseApiRead && sealedCalls.last().first == "api-read") {
                loseApiRead = false
                throw com.mindtravel.reduction.runtime.api.NetworkException("lost encrypted reply")
            }
            return result.toString()
        }
        override fun publicKey() = "fixture-public-key"
        override fun pairedHostKey(profile: PcProfile) = "fixture-pinned"
        override fun isConnected() = true
        override fun connect(profile: PcProfile) = error("No network")
        override fun info(profile: PcProfile): PcInfo = error("No network")
        override fun exec(profile: PcProfile,command: String): String = error("Unpinned")
        override fun send(profile: PcProfile,command: String,input: ByteArray): String = error("Unpinned")
        override fun watchUpdates(profile: PcProfile,manifestUrl: String,onLine: (String)->Unit): AutoCloseable = error("No network")
        override fun close() = Unit
    }

    private companion object {
        val windowsEndpoint = PhoneBackendEndpoint(PhoneBackendEndpoint.configured.port, windows = true)
    }

    @Test fun connectionReadinessComesFromTheAuthenticatedCurrentCatalog() {
        val f = Fixture(temporary.newFolder(), "reduction-sync").apply { state = "ready" }
        assertEquals(com.mindtravel.reduction.platform.android.pc.ui.ComputerAccess.READY,
            f.controller.verifyConnection(f.profile, CancelSignal()))
        f.state = "modern"
        assertEquals(com.mindtravel.reduction.platform.android.pc.ui.ComputerAccess.AUTHORIZATION_REQUIRED,
            f.controller.verifyConnection(f.profile, CancelSignal()))
        val unpaired = Fixture(temporary.newFolder(), "reduction-sync", paired = false)
        assertEquals(com.mindtravel.reduction.platform.android.pc.ui.ComputerAccess.PAIRING_REQUIRED,
            unpaired.controller.verifyConnection(unpaired.profile, CancelSignal()))
        assertTrue(unpaired.sealedCalls.isEmpty())
        assertTrue(f.legacyCalls.isEmpty())
    }

    @Test fun anAuthenticatedButMalformedCatalogCannotProveReadiness() {
        val f = Fixture(temporary.newFolder(), "reduction-sync").apply { state = "ready-malformed" }
        assertThrows(IllegalArgumentException::class.java) {
            f.controller.verifyConnection(f.profile, CancelSignal())
        }
    }

    @Test fun cancellationStopsCapabilityCatalogBeforeSubmittingAModelOrTool() {
        val f = Fixture(temporary.newFolder(), "reduction-sync")
        val entered = java.util.concurrent.CountDownLatch(1)
        val cancelled = java.util.concurrent.CountDownLatch(1)
        val signal = CancelSignal()
        f.beforeTransport = { _, cancellation ->
            check(cancellation === signal)
            cancellation.onCancel { cancelled.countDown() }.use {
                entered.countDown()
                assertTrue(cancelled.await(3, java.util.concurrent.TimeUnit.SECONDS))
                cancellation.ensureActive()
            }
        }
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val pending = executor.submit<Any> {
                f.controller.assistantCapabilities(f.profile, "cancel-catalog", "fixture", null, signal) { emptyList() }
            }
            assertTrue(entered.await(3, java.util.concurrent.TimeUnit.SECONDS))
            signal.cancel()
            val error = assertThrows(java.util.concurrent.ExecutionException::class.java) {
                pending.get(3, java.util.concurrent.TimeUnit.SECONDS)
            }
            assertTrue(error.cause is java.util.concurrent.CancellationException)
            assertTrue(f.sealedCalls.isEmpty())
        } finally {
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(3, java.util.concurrent.TimeUnit.SECONDS))
        }
    }

    @Test fun permanentTransportFailuresAreNotRetriedAsNetworkInterruptions() {
        val f = Fixture(temporary.newFolder(), "reduction-sync")
        val signal = CancelSignal()
        var attempts = 0
        f.beforeTransport = { _, current ->
            if (current === signal) {
                attempts++
                throw ApiException("fixture permanent protocol rejection")
            }
        }
        assertThrows(ApiException::class.java) {
            f.controller.codexResponse(f.profile, """{"model":"gpt-6.2-astra"}""".toByteArray(), signal)
        }
        assertEquals(1, attempts)
    }

    @Test fun remoteCloseHasItsOwnDeadlineAndCannotBlockTheCompletedReply() {
        val f = Fixture(temporary.newFolder(), "reduction-sync")
        var cleanup: CancelSignal? = null
        f.beforeTransport = { _, signal ->
            if (f.sealedCalls.lastOrNull()?.first == "codex-read") {
                cleanup = requireNotNull(signal)
                val stopped = java.util.concurrent.CountDownLatch(1)
                signal.onCancel { stopped.countDown() }.use {
                    assertTrue(stopped.await(3, java.util.concurrent.TimeUnit.SECONDS))
                    signal.ensureActive()
                }
            }
        }
        assertEquals("sealed-response", f.call())
        assertTrue(requireNotNull(cleanup).isCancelled)
        assertEquals(listOf("codex-start", "codex-read"), f.sealedCalls.map { it.first })
    }

    @Test fun deliveredReportAndOriginalUsePairedReadRouteAndHonorRevocation() {
        val f = Fixture(temporary.newFolder())
        val ticket = "00000000-0000-4000-8000-000000000001"
        for (action in listOf("report-page", "task-original")) {
            val args = JSONObject().put("project", "alpha").put("scope", "fixture-bound-scope").put("ticket", ticket)
            if (action == "report-page") args.put("revision", "b".repeat(64)).put("reportPage", 0)
            else args.put("id", "output-n1-1").put("sha256", "c".repeat(64)).put("offset", 0)
            f.taskReply = { packet ->
                assertEquals(action, packet.getString("action"))
                assertTrue(args.similar(packet.getJSONObject("args")))
                JSONObject().put("received", action)
            }
            assertEquals(action, (f.controller.readTasks(action, args) as JSONObject).getString("received"))
        }
        assertEquals(listOf("task", "task"), f.sealedCalls.map { it.first })
        assertTrue(f.legacyCalls.isEmpty())
        assertThrows(IllegalArgumentException::class.java) { f.controller.readTasks("submit", JSONObject()) }
        f.state = "revoked"
        assertThrows(IllegalStateException::class.java) { f.controller.readTasks("report-page", JSONObject()) }
    }

    @Test fun ordinaryAndSyncOnlyAccountsUseSealedNativeAstraWhenPaired() {
        for (user in listOf("ordinary","reduction-sync")) {
            val f = Fixture(temporary.newFolder(),user)
            assertEquals("sealed-response",f.call())
            assertEquals("sealed-response",f.call())
            assertEquals(listOf("codex-start","codex-read","codex-close").let { it+it },f.sealedCalls.map { it.first })
            assertTrue(f.legacyCalls.isEmpty())
            if (user=="reduction-sync") {
                assertTrue(f.probes.isEmpty())
                assertTrue(f.sealedCalls.all { it.second==PhoneWorkspaceControl.COMMAND })
            } else assertEquals(1,f.probes.size)
        }
    }

    @Test fun onlyTheConfiguredDesktopWithThePairedLibraryGetsControlPackets() {
        val f = Fixture(temporary.newFolder()).apply { directMatches=false;windowsMatches=true }
        assertEquals("sealed-response",f.call())
        val fixedPortProbes = listOf(PhoneBackendEndpoint.configured, windowsEndpoint).map { it.command(PhoneBackendRoute.HEALTH) }
        assertEquals(fixedPortProbes, f.probes)
        assertTrue(f.sealedCalls.all { it.second == windowsEndpoint.command(PhoneBackendRoute.CONTROL) })
        assertTrue(f.legacyCalls.isEmpty())
        val wrong = Fixture(temporary.newFolder()).apply { directMatches=false;windowsMatches=false }
        assertThrows(ApiException::class.java){ wrong.call() }
        // The existing reconnect retry rechecks the same fixed entry before rejecting the other library.
        assertEquals(fixedPortProbes + fixedPortProbes, wrong.probes)
        assertTrue(wrong.sealedCalls.isEmpty() && wrong.legacyCalls.isEmpty())
    }

    @Test fun phoneDiagnosticsLinkTheExactAuthenticatedTransportWithoutForwardingDiagnosticFields() {
        val f = Fixture(temporary.newFolder())
        val log = com.mindtravel.reduction.logging.diagnostics.DiagnosticLog(temporary.newFolder())
        val origin = log.span("phone-origin","conversation",JSONObject().put("conversationId","conversation-fixture")
            .put("originMessageId","phone-origin").put("requestId","local-model"))
        val request = JSONObject().put("model","gpt-6.2-astra")
        assertEquals("sealed-response",f.controller.codexResponse(f.profile,request.toString().toByteArray(),CancelSignal(),origin).body)
        val start = f.sealedPackets.single { it.getString("operation")=="codex-start" }
        val rows = log.readTrace("phone-origin")
        val events = (0 until rows.length()).map(rows::getJSONObject)
        val event = events.single { it.getString("eventType")=="phone.transport.request" }
        assertEquals(start.getString("id"),event.getJSONObject("businessRefs").getString("transportRequestId"))
        assertEquals("phone-origin",event.getJSONObject("businessRefs").getString("originMessageId"))
        val link = event.getJSONArray("links").getJSONObject(0)
        assertEquals(start.getString("id"),link.getString("transportRequestId"))
        assertEquals(com.mindtravel.reduction.plugin.model.adapters.chat.DiagnosticModelData.requestDigest(request),link.getString("requestDigest"))
        assertEquals(setOf("protocol","operation","credential","id","request","responseFormat"),start.keys().asSequence().toSet())
        assertEquals(com.mindtravel.reduction.runtime.api.model.ModelTransportResponse.FORMAT,start.getString("responseFormat"))
        val ended = events.single { it.getString("eventType")=="phone.transport.closed" }
        val data = JSONObject(log.readEvidence(ended.getJSONObject("dataRef")).toString(Charsets.UTF_8))
        assertTrue(data.getBoolean("resultObserved"))
        assertTrue(data.getBoolean("closeAcknowledged"))
        assertFalse(data.getBoolean("remoteStoppedObserved"))
        assertFalse(events.any { it.getString("eventType")=="cancellation.observed" })
        log.close()
    }

    @Test fun denialEmptyCatalogDisabledProviderAndFailedReadsCannotDowngrade() {
        for (reason in listOf("revoked","explicit-denial","empty","disabled")) {
            val f=Fixture(temporary.newFolder())
            assertEquals("sealed-response",f.call())
            f.state=reason
            assertThrows(ApiException::class.java){ f.call() }
            assertTrue(reason,f.legacyCalls.isEmpty())
        }
        val read=Fixture(temporary.newFolder()).apply { failRead=true;readError="缺少手机话轮标识" }
        assertThrows(ApiException::class.java){ read.call() }
        assertTrue(read.legacyCalls.isEmpty())
    }

    @Test fun noAccountFallsBackToAnSshBearerHeader() {
        for (user in listOf("ordinary","reduction-sync")) {
            val fresh = Fixture(temporary.newFolder(),user,paired=false)
            assertThrows(ApiException::class.java){ fresh.call() }
            assertTrue(fresh.sealedCalls.isEmpty() && fresh.legacyCalls.isEmpty())
            val old = Fixture(temporary.newFolder(),user).apply { state="old" }
            assertThrows(ApiException::class.java){ old.call() }
            assertTrue(old.legacyCalls.isEmpty())
        }
    }

    @Test fun sealedApiRouteResumesDroppedPollsWithoutForwardingPhoneSettings() {
        val model = com.mindtravel.reduction.runtime.chat.model.PairedApiModel(com.mindtravel.reduction.runtime.chat.model.PairedModelRole.ASSISTANT,"dsh","fixture")
        val f = Fixture(temporary.newFolder(),"reduction-sync")
        val offsets = mutableListOf<Int>()
        var started = ""
        val final = JSONObject().put("version",1).put("provider","dsh").put("model","fixture")
            .put("message",JSONObject().put("role","assistant").put("content","一二")).put("finish_reason","stop").toString()
        f.apiReply = { packet ->
            val id = packet.getString("id")
            when (packet.getString("operation")) {
                "api-start" -> {
                    assertEquals("",started); started = id
                    val body = packet.getJSONObject("request")
                    assertEquals(setOf("profile","model","inference"),body.keys().asSequence().toSet())
                    assertEquals("assistant",body.getJSONObject("inference").getString("role"))
                    assertFalse(body.toString().contains("phone-secret"))
                    assertFalse(body.toString().contains("phone.invalid"))
                    JSONObject().put("scope","d".repeat(64))
                }
                "api-read" -> {
                    assertEquals(started,id)
                    val offset = packet.getInt("offset"); offsets += offset
                    if (offset == 0) JSONObject().put("delta","一") else JSONObject().put("delta","二").put("result",final)
                }
                else -> { assertEquals("api-close",packet.getString("operation")); assertEquals(started,id); JSONObject() }
            }
        }
        assertEquals(0,requireNotNull(f.controller.modelAvailability()).length())
        assertTrue(f.sealedCalls.isEmpty())
        f.controller.drain(f.profile)
        val beforeUi = f.sealedCalls.size
        repeat(3) {
            assertEquals("fixture",requireNotNull(f.controller.modelAvailability()).getJSONObject("roles").getJSONObject("assistant").getString("model"))
        }
        assertEquals(beforeUi,f.sealedCalls.size)
        f.loseApiRead = true
        val request = com.mindtravel.reduction.runtime.chat.model.ChatRequest("phone-secret","fixture",listOf(
            com.mindtravel.reduction.runtime.api.model.ChatMessage(com.mindtravel.reduction.runtime.api.model.Role.USER,"普通问句")),emptyList(),
            modelPlugin="dsh",apiBase="https://phone.invalid")
        val text = StringBuilder()
        requireNotNull(f.controller.apiGateway(f.profile,model)).stream(request) {
            if (it is com.mindtravel.reduction.runtime.api.model.ChatStreamEvent.Content) text.append(it.text)
        }
        assertEquals(listOf(0,0,1),offsets)
        assertEquals("一二",text.toString())
        assertTrue(f.legacyCalls.isEmpty())
        val unpaired = Fixture(temporary.newFolder(),paired=false)
        assertNull(unpaired.controller.apiGateway(unpaired.profile,model))
    }
}
