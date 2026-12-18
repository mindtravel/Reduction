package com.mindtravel.reduction.platform.android.sync

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.LibraryId
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.sync.SealedPersonalExchange
import com.mindtravel.reduction.platform.android.pc.ui.ComputerAccess
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.materials.BlobHash
import com.mindtravel.reduction.runtime.api.pc.PcInfo
import com.mindtravel.reduction.runtime.api.pc.PcProfile
import com.mindtravel.reduction.runtime.api.pc.TestPcGateway
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** PM01–PM05: the computer's task roles come with the sealed connection check and stay bound to it. */
class PhoneTaskModelsTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun taskModelsStayBoundToTheCurrentAuthorizedConnection() {
        val f = Fixture(temporary.newFolder())
        val trace = org.json.JSONArray()
        fun model(): String? = f.control.modelAvailability()?.optJSONObject("taskRoles")?.optJSONObject("assistant")?.getString("model")
        fun observe(event: String) = model().also { m ->
            trace.put(JSONObject().put("event", event).put("role", m?.let { JSONObject().put("model", it) } ?: JSONObject.NULL))
        }
        assertEquals(ComputerAccess.READY, f.control.verifyConnection(f.profile, CancelSignal()))
        assertEquals("PM01", "test-a", observe("PM01")); assertEquals(1, f.changes)
        f.control.verifyConnection(f.profile, CancelSignal())
        assertEquals("identical roles are not news", 1, f.changes)
        f.model = "test-b"; f.control.verifyConnection(f.profile, CancelSignal())
        assertEquals("PM02", "test-b", observe("PM02")); assertEquals(2, f.changes)
        f.generation++
        assertEquals("PM03", null, observe("PM03"))
        f.control.verifyConnection(f.profile, CancelSignal())
        assertEquals("PM01 again", "test-b", observe("PM01"))
        f.authorized = false
        assertEquals(ComputerAccess.AUTHORIZATION_REQUIRED, f.control.verifyConnection(f.profile, CancelSignal()))
        assertEquals("PM04", null, observe("PM04"))
        f.authorized = true; f.control.verifyConnection(f.profile, CancelSignal())
        assertEquals("PM01 again", "test-b", observe("PM01"))
        f.replacePeer()
        assertEquals("PM05", null, observe("PM05"))
        System.getProperty("reduction.phoneWorkspaceEvidence")?.let {
            File(it, "paired-models.json").apply { parentFile.mkdirs(); writeText(trace.toString()) }
        }
        assertEquals(listOf("check"), f.operations.distinct())
    }

    private class Fixture(private val folder: File) : TestPcGateway() {
        val profile = PcProfile("task-models.fixture", 22, "reduction-sync")
        private val phoneStore = PersonalStore(JdbcLedger(File(folder, "phone.sqlite3")))
        private val client = SealedPersonalExchange(phoneStore)
        private val phone = BlobHash.of(publicKey().toByteArray(Charsets.UTF_8)).value
        private var desktopNumber = 0
        private var desktop = newDesktop()
        val operations = mutableListOf<String>()
        var generation = 1L
        var changes = 0
        var model = "test-a"
        var authorized = true
        val control = PhoneWorkspaceControl(client, this, { profile }, connectionGeneration = { generation }, taskModelsChanged = { changes++ })

        init { pairCurrentDesktop() }

        private fun newDesktop() = SealedPersonalExchange(PersonalStore(JdbcLedger(File(folder, "desktop-" + desktopNumber++ + ".sqlite3"))))

        private fun pairCurrentDesktop() {
            val library = LibraryId(desktop.health().getString("library"))
            val reply = desktop.pairDirect(JSONObject().put("phone", phone).put("library", library.value))
            client.saveDirectPairing(reply, library, phone) { true }
        }

        fun replacePeer() {
            phoneStore.transaction {
                setMeta("seal.desktopLibrary", null)
                setMeta("seal.ownPhone", null)
                setMeta("seal.desktopKey", null)
            }
            desktop = newDesktop()
            pairCurrentDesktop()
        }

        override fun sendToPinnedHost(profile: PcProfile, hostKey: String, command: String, input: ByteArray,
                                      cancellation: CancelSignal?): String =
            desktop.acceptControl(JSONObject(String(input, Charsets.UTF_8))) { _, packet ->
                operations += packet.getString("operation")
                val roles = JSONObject().put("assistant", JSONObject().put("provider", "fixture").put("model", model).put("configured", true))
                JSONObject().put("protocol", "workspace-control-v1")
                    .put("value", if (authorized) JSONObject().put("authorized", true).put("taskRoles", roles) else JSONObject())
            }.toString()

        override fun publicKey() = "task-models-phone-key"
        override fun pairedHostKey(profile: PcProfile) = "task-models-pin"
        override fun isConnected() = true
        override fun connect(profile: PcProfile) = error("Unexpected connection")
        override fun info(profile: PcProfile): PcInfo = error("Unexpected info")
        override fun exec(profile: PcProfile, command: String): String = error("Unpinned execution")
        override fun send(profile: PcProfile, command: String, input: ByteArray): String = error("Unpinned send")
    }
}
