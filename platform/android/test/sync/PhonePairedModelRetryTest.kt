package com.mindtravel.reduction.platform.android.sync

import com.mindtravel.reduction.checks.phonecontrol.PhoneControlRetryDesktop
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.LibraryId
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.sync.SealedPersonalExchange
import com.mindtravel.reduction.runtime.api.ApiException
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.NetworkException
import com.mindtravel.reduction.runtime.api.materials.BlobHash
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.pc.PcInfo
import com.mindtravel.reduction.runtime.api.pc.PcProfile
import com.mindtravel.reduction.runtime.api.pc.TestPcGateway
import com.mindtravel.reduction.runtime.api.settings.ModelApi
import com.mindtravel.reduction.runtime.api.settings.RoleModelProfile
import com.mindtravel.reduction.runtime.api.settings.RoleModels
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.model.PairedApiModel
import com.mindtravel.reduction.runtime.model.PairedModelRole
import com.mindtravel.reduction.runtime.model.TestChatGateway
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** The phone's model transport retries one request ID through relay outages, against the real desktop endpoint. */
class PhonePairedModelRetryTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun relayOutageShorterThanTheBudgetIsRetriedWithTheSameIdAndDoesNotMarkTheComputerUnavailable() {
        val f = Fixture(temporary.newFolder(), budgetMs = 5_000)
        f.relayDown = 3 // three gateway errors, as while the desktop tunnel reconnects
        assertEquals("fixture-result", f.stream())
        val starts = f.sent.filter { it.first == "api-start" }
        assertEquals(4, starts.size)
        assertEquals("A retry keeps the request ID", 1, starts.map { it.second }.distinct().size)
        assertEquals("Only delivered starts reach the desktop", 1, f.delivered.count { it == "api-start" })
        assertEquals(1, f.effects.get())
        assertEquals("A recovered outage never reports the computer unavailable", 0, f.failures.size)
        assertTrue("The start is closed after the result", "api-close" in f.delivered)
    }

    @Test fun outageLongerThanTheBudgetFailsOnceAndReportsTheConnectionOnce() {
        val f = Fixture(temporary.newFolder(), budgetMs = 600)
        f.relayDown = Int.MAX_VALUE
        val started = System.nanoTime()
        val failure = runCatching { f.stream() }.exceptionOrNull()
        val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        assertEquals("PhoneModelExecutionUncertain", failure?.javaClass?.simpleName)
        assertTrue(failure?.cause is NetworkException)
        assertTrue("Backoff waits within the budget, not one immediate failure", elapsed >= 300)
        assertTrue("Several attempts within the budget", f.sent.count { it.first == "api-start" } >= 3)
        assertEquals(1, f.sent.filter { it.first == "api-start" }.map { it.second }.distinct().size)
        assertEquals("The connection is reported lost once, when the budget is spent", 1, f.failures.size)
        assertEquals(0, f.effects.get())
    }

    @Test fun refusalThatIsNotAGatewayErrorIsNotRetried() {
        val f = Fixture(temporary.newFolder(), budgetMs = 5_000)
        f.refuse = true
        val failure = runCatching { f.stream() }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertEquals(1, f.sent.count { it.first == "api-start" })
    }

    private class Fixture(folder: File, budgetMs: Long) : TestPcGateway() {
        val profile = PcProfile("retry.fixture", 22, "reduction-sync")
        private val model = PairedApiModel(PairedModelRole.ASSISTANT, "deepseek", "fixture", com.mindtravel.reduction.runtime.model.ModelCapabilities.unknown)
        private val request = ChatRequest("", "fixture", listOf(ChatMessage(Role.USER, "fixture")), emptyList(), modelPlugin = "deepseek")
        private val phone = SealedPersonalExchange(PersonalStore(JdbcLedger(File(folder, "phone.sqlite3"))))
        private val desktopExchange = SealedPersonalExchange(PersonalStore(JdbcLedger(File(folder, "desktop.sqlite3"))))
        @Volatile var relayDown = 0
        @Volatile var refuse = false
        val effects = AtomicInteger()
        val sent = CopyOnWriteArrayList<Pair<String, String>>()
        val delivered = CopyOnWriteArrayList<String>()
        val failures = CopyOnWriteArrayList<Throwable>()
        private val upstream = object : TestChatGateway() {
            override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) {
                effects.incrementAndGet()
                onEvent(ChatStreamEvent.Content("fixture-result"))
                onEvent(ChatStreamEvent.Finished("stop"))
                onEvent(ChatStreamEvent.Done)
            }
        }
        private val desktop: PhoneControlRetryDesktop
        val control: PhoneWorkspaceControl

        init {
            val role = RoleModelProfile("deepseek", mapOf("deepseek" to ModelApi("https://unused.invalid/v1", "fixture", "fixture-key")))
            desktop = PhoneControlRetryDesktop(File(folder, "config").apply { mkdirs() },
                AppSettings(roleModels = RoleModels(role, role, role)), { desktopExchange.desktopControlIdentity() }, upstream)
            val phoneKey = BlobHash.of(publicKey().toByteArray()).value
            val library = desktopExchange.health().getString("library")
            val paired = desktopExchange.pairDirect(JSONObject().put("phone", phoneKey).put("library", library))
            desktop.grant(requireNotNull(desktopExchange.desktopControlIdentity()))
            phone.saveDirectPairing(paired, LibraryId(library), phoneKey) { true }
            control = PhoneWorkspaceControl(phone, this, { profile }, File(folder, "questions"), { true }, {},
                connectionFailed = { _, _, error -> failures += error }, retryBudgetMs = budgetMs, retryFirstDelayMs = 50)
        }

        fun stream(): String {
            var text = ""
            requireNotNull(control.apiGateway(profile, model)).stream(request) { if (it is ChatStreamEvent.Content) text += it.text }
            return text
        }

        override fun sendToPinnedHost(profile: PcProfile, hostKey: String, command: String, input: ByteArray,
                                      cancellation: CancelSignal?): String {
            cancellation?.ensureActive()
            val packet = JSONObject(String(input, Charsets.UTF_8))
            var lost: Exception? = null
            val reply = desktopExchange.acceptControl(packet) { identity, payload ->
                val operation = payload.getString("operation")
                sent += operation to payload.optString("id")
                if (refuse) lost = IllegalStateException("电脑配对已失效，请重新扫码连接")
                else if (operation == "api-start" && relayDown > 0) {
                    relayDown--
                    // What PhoneRelayClient now raises for a 502/503/504 from the relay.
                    lost = NetworkException("电脑暂时不可用")
                }
                if (lost != null) JSONObject() else {
                    delivered += operation
                    desktop.exchange(identity, payload)
                }
            }
            lost?.let { throw it }
            return reply.toString()
        }

        override fun publicKey() = "retry-fixture-phone-key"
        override fun pairedHostKey(profile: PcProfile) = "retry-fixture-pin"
        override fun isConnected() = true
        override fun connect(profile: PcProfile) = Unit
        override fun info(profile: PcProfile): PcInfo = error("Unexpected info")
        override fun exec(profile: PcProfile, command: String): String = error("Unpinned command")
        override fun send(profile: PcProfile, command: String, input: ByteArray): String = error("Unpinned command")
    }
}
