package com.mindtravel.reduction.platform.android.sync

import com.mindtravel.reduction.app.desktophost.http.DesktopUpdateRoutes
import com.mindtravel.reduction.app.desktophost.pairing.DesktopPhoneRoutes
import com.mindtravel.reduction.app.desktophost.pairing.RelayTunnel
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.LibraryId
import com.mindtravel.reduction.data.storage.library.MessageId
import com.mindtravel.reduction.data.storage.library.PersonalMessage
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.sync.PersonalExchange
import com.mindtravel.reduction.data.sync.SealedPersonalExchange
import com.mindtravel.reduction.logging.diagnostics.Logs
import com.mindtravel.reduction.runtime.api.materials.BlobHash
import com.mindtravel.reduction.runtime.api.materials.Card
import com.mindtravel.reduction.runtime.api.materials.CardId
import com.mindtravel.reduction.runtime.api.pc.TestPcGateway
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.config.TestSettingsGateway
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * 跨端测试：电脑端和手机端在同一个 JVM 里一起工作，不需要真机和模型额度。
 *
 * 电脑端是真实的 [DesktopPhoneRoutes] 和 [RelayTunnel]，手机端是真实的 [PhoneRelayClient]、
 * [ComputerGateway] 和 [PhoneSync]，两边各有一个 SQLite 个人库；中间的中转服务器是测试用的
 * [FakeRelayServer] 子进程（线上中转不在本仓库）。消息交给电脑主线回答由 OneConversationTest 覆盖，
 * 本测试只管消息经真实中转往返。入口是 `./gradlew :crossDeviceCheck`，说明见
 * docs/dev/release-workflow.md 的“跨端测试”一节。
 */
class CrossDeviceTest {
    @get:Rule val tmp = TemporaryFolder()

    private val library = "6f0e9a52-1c4b-4c8e-9d43-0b5f3c2a7e11"
    private val phoneKey = "cross-device phone"
    private val phoneId = BlobHash.of(phoneKey.toByteArray()).value
    private lateinit var relay: Process
    private var port = 0
    private lateinit var desktopStore: PersonalStore
    private lateinit var desktopExchange: SealedPersonalExchange
    private lateinit var phoneStore: PersonalStore
    private lateinit var phoneExchange: SealedPersonalExchange
    private lateinit var tunnel: RelayTunnel
    private lateinit var phoneSync: PhoneSync
    private lateinit var scope: CoroutineScope
    /** What the computer handed on after each personal-library commit that changed it. */
    private val desktopApplied = CopyOnWriteArrayList<PersonalExchange.Result>()

    @Before fun start() {
        val desktopToken = "c3".repeat(32)
        val java = File(System.getProperty("java.home"), "bin/java").path
        relay = ProcessBuilder(java, "-cp", System.getProperty("reduction.fullTestClasspath") ?: error("missing test classpath"),
            "com.mindtravel.reduction.platform.android.sync.FakeRelayServerKt", library, desktopToken)
            .redirectErrorStream(true).start()
        port = relay.inputStream.bufferedReader().readLine()!!.trim().toInt()
        val relayUrl = "http://127.0.0.1:$port/Reduction/relay"

        // 电脑端：个人库、手机路由和中转隧道。
        desktopStore = PersonalStore(JdbcLedger(File(tmp.root, "desktop.db")), LibraryId(library))
        desktopExchange = SealedPersonalExchange(desktopStore)
        val updates = DesktopUpdateRoutes(File(tmp.root, "desktop-data"), 8780, "beta") { desktopExchange.currentPairing() }
        val routes = DesktopPhoneRoutes(desktopExchange, updates, { desktopApplied += it },
            onPaired = { pair -> tunnel.allow(pair.phone, pair.relayCredential()) })
        tunnel = RelayTunnel(relayUrl, desktopToken, { method, target, headers, body ->
            val split = target.indexOf('?')
            routes.handle(method, if (split < 0) target else target.substring(0, split),
                if (split < 0) null else target.substring(split + 1), headers, body, fromRelay = true)
        }, currentCredential = { desktopExchange.currentPairing()?.let { it.phone to it.relayCredential() } })
        tunnel.start()
        waitUntil("电脑隧道没有连上中转") { relayState().optInt("tunnelConnections") >= 1 }

        // 手机端：没有直连，只走中转。
        phoneStore = PersonalStore(JdbcLedger(File(tmp.root, "phone.db")))
        phoneExchange = SealedPersonalExchange(phoneStore)
        val noDirectLink = object : TestPcGateway() {
            override fun publicKey() = phoneKey
        }
        val computer = ComputerGateway(noDirectLink, PhoneRelayClient(relayUrl), phoneExchange) { phoneId }
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        phoneSync = PhoneSync(phoneExchange, computer, TestSettingsGateway(AppSettings(pcHost = "", pcPort = 22, pcUser = "")),
            scope, computer = computer)
    }

    @After fun stop() {
        if (::tunnel.isInitialized) tunnel.close()
        if (::scope.isInitialized) scope.cancel()
        if (::relay.isInitialized) {
            relay.destroy()
            if (!relay.waitFor(3, TimeUnit.SECONDS)) relay.destroyForcibly()
        }
    }

    @Test fun pairingThroughTheRelayLeavesTheSameKeyOnBothSides() {
        pair()
        val desktopPair = requireNotNull(desktopExchange.currentPairing())
        val phonePair = requireNotNull(phoneExchange.pairing(LibraryId(library), phoneId))
        assertEquals(desktopPair.keyMaterial(), phonePair.keyMaterial())
        assertEquals(32, Base64.getDecoder().decode(desktopPair.keyMaterial()).size)
        assertEquals(phoneId, desktopPair.phone)
        assertFalse("中转只见摘要，不见密钥", relayState().toString().contains(desktopPair.keyMaterial()))
    }

    @Test fun personalLibraryGoesFullThenDeltaAndFallsBackToFull() {
        pair()
        val phoneCard = CardId("phone-card")
        val desktopCard = CardId("desktop-card")
        phoneStore.transaction { put(Card(phoneCard, "手机卡", document = "v1")) }
        desktopStore.transaction { put(Card(desktopCard, "电脑卡", document = "电脑正文")) }
        assertEquals(listOf("full"), desktopModes { exchange() })
        assertEquals("v1", desktopStore.card(phoneCard)?.document)
        assertEquals("电脑正文", phoneStore.card(desktopCard)?.document)

        phoneStore.transaction { put(phoneStore.card(phoneCard)!!.copy(document = "v2")) }
        assertEquals(listOf("delta"), desktopModes { exchange() })
        assertEquals("v2", desktopStore.card(phoneCard)?.document)

        // 电脑丢了约定基线（例如刚从不存基线的旧版升级）：这一轮回退到全量，之后恢复增量。
        desktopStore.transaction { setMeta("sync.agreed", null) }
        phoneStore.transaction { put(phoneStore.card(phoneCard)!!.copy(document = "v3")) }
        assertEquals(listOf("fallback:no-agreed-baseline", "full"), desktopModes { exchange() })
        assertEquals("v3", desktopStore.card(phoneCard)?.document)
        phoneStore.transaction { put(phoneStore.card(phoneCard)!!.copy(document = "v4")) }
        assertEquals(listOf("delta"), desktopModes { exchange() })
        assertEquals(phoneStore.snapshot(), desktopStore.snapshot())
    }

    @Test fun phoneMessageReachesTheComputerAndTheReplyComesBack() {
        pair()
        val asked = PersonalMessage(MessageId("phone-question"), "user", "手机上问的一句", 1_000)
        phoneStore.transaction { put(asked) }
        exchange()
        assertEquals(asked, desktopStore.messages().single { it.id == asked.id })
        assertTrue("电脑收到后交给了本机处理", desktopApplied.any { it.changed })

        val answer = PersonalMessage(MessageId("desktop-answer"), "assistant", "电脑的回答", 2_000)
        desktopStore.transaction { put(answer) }
        exchange()
        assertEquals(answer, phoneStore.messages().single { it.id == answer.id })
        assertEquals(phoneStore.messages(), desktopStore.messages())
    }

    @Test fun aMessageThatFailedWhileTheRelayWasDownIsSentAgainAfterReconnect() {
        pair()
        exchange()
        val asked = PersonalMessage(MessageId("sent-offline"), "user", "断线时发的一句", 3_000)
        phoneStore.transaction { put(asked) }
        get("/debug/drop-tunnel")
        waitUntil("电脑隧道没有进入重连") { tunnel.state == "reconnecting" }
        assertNotNull("中转断开时这一轮必须失败", runCatching { exchange() }.exceptionOrNull())
        assertEquals("retry", phoneSync.libraryState())
        assertNull(desktopStore.messages().firstOrNull { it.id == asked.id })

        val credential = requireNotNull(phoneExchange.pairing(LibraryId(library), phoneId)).relayCredential()
        waitUntil("电脑隧道没有重连", timeoutMs = 15_000) {
            tunnel.state == "online" && relayState().getJSONObject("allowed").optString(sha(credential)) == phoneId
        }
        exchange()
        assertEquals("synced", phoneSync.libraryState())
        assertEquals(asked, desktopStore.messages().single { it.id == asked.id })
        exchange()
        assertEquals("重发不产生第二份", 1, desktopStore.messages().count { it.id == asked.id })
    }

    private fun pair() {
        phoneSync.joinRelay(desktopExchange.issueInvitation())
        val credential = requireNotNull(desktopExchange.currentPairing()).relayCredential()
        waitUntil("中转没有放行新配对的手机") { relayState().getJSONObject("allowed").optString(sha(credential)) == phoneId }
    }

    private fun exchange() {
        phoneSync.exchangeWith(ComputerGateway.PROFILE)
    }

    /** The commit modes the computer logged while [work] ran: `full`, `delta` or `fallback:<reason>`. */
    private fun desktopModes(work: () -> Unit): List<String> {
        val start = Logs.since(Long.MAX_VALUE).second
        work()
        return Logs.since(start).first.filter { "bytes in=" in it }
            .map { it.substringAfter("Personal sync ").substringBefore(": records") }
    }

    private fun relayState(): JSONObject = JSONObject(get("/debug/state"))

    private fun get(path: String): String = OkHttpClient().newCall(Request.Builder().url("http://127.0.0.1:$port$path").build())
        .execute().use { response -> check(response.isSuccessful) { "relay $path: ${response.code}" }; response.body!!.string() }

    private fun waitUntil(message: String, timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (System.nanoTime() < deadline) {
            if (runCatching(condition).getOrDefault(false)) return
            Thread.sleep(20)
        }
        fail(message)
    }

    private fun sha(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
}
