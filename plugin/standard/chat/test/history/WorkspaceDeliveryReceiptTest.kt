package com.mindtravel.reduction.plugin.standard.chat.history



import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.runtime.api.storage.LedgerConnection
import com.mindtravel.reduction.runtime.api.storage.LedgerSql
import com.mindtravel.reduction.data.storage.library.LibraryId
import com.mindtravel.reduction.data.storage.library.PersonalStore
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WorkspaceDeliveryReceiptTest {
    @get:Rule val temp = TemporaryFolder()
    private val text = "已核对原件，金额 42。\n[结果](#card=report) 😀"
    private val speech = "金额是 42。"
    private fun history(store: PersonalStore, root: File) = HistoryRepository(store, File(root, "context")) { null }
    private fun identity(store: PersonalStore) = HistoryRepository.DeliveryIdentity("a".repeat(64), "original", 10L,
        "desktop", "desktop", store.libraryId.value)
    private fun result(identity: HistoryRepository.DeliveryIdentity) = HistoryRepository.Snapshot(listOf(
        HistoryRepository.Entry(identity.originMessageId, "user", "核对这份资料", identity.originAt),
        HistoryRepository.Entry(identity.lineId, "assistant", text, 11L, speech = speech)
    ), 0L, setOf(identity.lineId), identity)
    private fun read(history: HistoryRepository, identity: HistoryRepository.DeliveryIdentity) =
        history.workspaceDeliveryReceipt(identity.deliveryId, identity.originMessageId, identity.originAt,
            identity.targetSource, identity.recipientSource, identity.expectedLibraryId)
    private fun step(trace: JSONArray, event: String, history: HistoryRepository, identity: HistoryRepository.DeliveryIdentity,
                     rejected: JSONObject? = null) {
        val receipt = read(history, identity)
        val state = when (receipt?.getString("outcome")) { "saved" -> "Saved"; "cleared" -> "Cleared"; else -> "Pending" }
        trace.put(JSONObject().put("event", event).put("state", state).put("receipt", receipt ?: JSONObject.NULL)
            .apply { if (rejected != null) put("rejectedLookup", rejected) })
    }
    private fun evidence(name: String, trace: JSONArray) {
        System.getProperty("workspaceReceiptEvidence")?.let { dir ->
            File(dir).mkdirs(); File(dir, "$name.json").writeText(JSONObject().put("trace", trace).toString(2))
        }
    }

    @Test fun committedIdentityAndDisplaySurviveReopenAndClearIsASeparateFact() {
        val dir = temp.newFolder()
        val file = File(dir, "personal.sqlite3")
        val store = PersonalStore(JdbcLedger(file))
        val history = history(store, dir)
        val identity = identity(store)
        val writer = history.load {}
        val trace = JSONArray()
        assertNull(read(history, identity))
        assertEquals(HistoryRepository.SaveResult.SAVED, writer.save(result(identity), false))
        assertEquals(text, read(history, identity)!!.getString("displayed"))
        assertEquals(setOf("outcome", "displayed"), read(history, identity)!!.keySet())
        step(trace, "HR01", history, identity)

        val reopened = history(PersonalStore(JdbcLedger(file)), dir)
        val restored = mutableListOf<HistoryRepository.Snapshot>()
        val nextWriter = reopened.load { restored.add(it) }
        val saved = restored.single().entries.single { it.id == identity.lineId }
        assertEquals(text, saved.content)
        assertEquals(speech, saved.speech)
        assertEquals(HistoryRepository.SaveResult.SAVED, nextWriter.save(restored.single().copy(delivery = identity), false))
        assertEquals(2, restored.single().entries.size)
        step(trace, "HR03", reopened, identity)
        for (wrong in listOf(identity.copy(originMessageId = "another"), identity.copy(originAt = 9),
            identity.copy(targetSource = "phone:x"), identity.copy(recipientSource = "phone:x"),
            identity.copy(expectedLibraryId = "other-library"))) assertNull(read(reopened, wrong))
        assertEquals(HistoryRepository.SaveResult.FAILED,
            nextWriter.save(result(identity.copy(originMessageId = "another")), false))
        assertEquals(text, read(reopened, identity)!!.getString("displayed"))
        step(trace, "HR04", reopened, identity, JSONObject().put("outcome", JSONObject.NULL).put("rejected", true))

        assertEquals(HistoryRepository.SaveResult.SAVED, nextWriter.save(HistoryRepository.Snapshot(emptyList(), 100, emptySet()), true))
        assertEquals("cleared", read(reopened, identity)!!.getString("outcome"))
        step(trace, "HR05", reopened, identity)
        assertFalse(reopened.recordClearedNotification(identity.deliveryId, "another", identity.originAt,
            identity.targetSource, identity.recipientSource, identity.expectedLibraryId) { emptyList() })
        assertTrue(reopened.recordClearedNotification(identity.deliveryId, identity.originMessageId, identity.originAt,
            identity.targetSource, identity.recipientSource, identity.expectedLibraryId) { emptyList() })
        assertEquals(100L, read(reopened, identity)!!.getLong("clearedAt"))
        assertEquals(setOf("outcome", "clearedAt"), read(reopened, identity)!!.keySet())
        val afterClear = history(PersonalStore(JdbcLedger(file)), dir)
        assertEquals(100L, read(afterClear, identity)!!.getLong("clearedAt"))
        assertNull(read(afterClear, identity.copy(originMessageId = "another")))
        assertFalse(afterClear.recordClearedNotification(identity.deliveryId, identity.originMessageId, identity.originAt,
            identity.targetSource, identity.recipientSource, "other-library") { emptyList() })
        step(trace, "HR07", afterClear, identity)
        evidence("lifecycle", trace)
    }

    @Test fun unboundLegacyRowNeedsAnExplicitClearReceiptBeforeItCanConfirmAnything() {
        val dir = temp.newFolder()
        val store = PersonalStore(JdbcLedger(File(dir, "personal.sqlite3")))
        val history = history(store, dir)
        val identity = identity(store)
        val writer = history.load {}
        assertEquals(HistoryRepository.SaveResult.SAVED, writer.save(result(identity).copy(delivery = null), false))
        assertEquals(HistoryRepository.SaveResult.SAVED, writer.save(HistoryRepository.Snapshot(emptyList(), 100, emptySet()), true))
        assertNull(read(history, identity))
        assertTrue(history.recordClearedNotification(identity.deliveryId, identity.originMessageId, identity.originAt,
            identity.targetSource, identity.recipientSource, identity.expectedLibraryId) { emptyList() })
        val trace = JSONArray()
        step(trace, "HR06", history, identity)
        assertEquals(100L, read(history, identity)!!.getLong("clearedAt"))
        assertNull(store.transaction { meta("history.results") })
        evidence("unseen-clear", trace)
    }

    @Test fun failedTransactionLeavesNeitherResultNorReceiptAndLegacyRowsCannotBackfillOne() {
        val dir = temp.newFolder()
        val file = File(dir, "personal.sqlite3")
        val ledger = object : LedgerConnection {
            var failCommit = false
            val actual = JdbcLedger(file)
            override fun <T> transaction(work: (LedgerSql) -> T): T = actual.transaction { sql ->
                work(sql).also { if (failCommit) throw IllegalStateException("Injected before SQLite COMMIT") }
            }
        }
        val store = PersonalStore(ledger)
        val identity = identity(store)
        val history = history(store, dir)
        val writer = history.load {}
        ledger.failCommit = true
        assertEquals(HistoryRepository.SaveResult.FAILED, writer.save(result(identity), false))
        ledger.failCommit = false
        val independent = PersonalStore(JdbcLedger(file))
        assertTrue(independent.messages().isEmpty())
        assertNull(independent.transaction { meta("history.results") })
        assertNull(independent.transaction { meta(identity.receiptKey) })
        val reopened = history(independent, dir)
        val trace = JSONArray()
        step(trace, "HR02", reopened, identity)
        val legacyWriter = reopened.load {}
        assertEquals(HistoryRepository.SaveResult.SAVED, legacyWriter.save(result(identity).copy(delivery = null), false))
        assertNull(read(reopened, identity))
        assertEquals(HistoryRepository.SaveResult.SAVED, legacyWriter.save(result(identity), false))
        assertNull(read(reopened, identity))
        assertNull(independent.transaction { meta(identity.receiptKey) })
        step(trace, "HR02", reopened, identity)
        evidence("unproven", trace)
    }

    @Test fun committedClearAndLibraryAdoptionRejectStaleDeliveryWriters() {
        val dir = temp.newFolder()
        val file = File(dir, "personal.sqlite3")
        val store = PersonalStore(JdbcLedger(file))
        val history = history(store, dir)
        val identity = identity(store)
        val stale = history.load {}
        val clearing = history(PersonalStore(JdbcLedger(file)), dir).load {}
        assertEquals(HistoryRepository.SaveResult.SAVED, clearing.save(HistoryRepository.Snapshot(emptyList(), 100, emptySet()), true))
        assertEquals(HistoryRepository.SaveResult.FAILED, stale.save(result(identity), false))
        assertNull(store.transaction { meta("history.results") })
        assertEquals(100L, store.transaction { JSONObject(meta("history.header")).getLong("clearedAt") })

        val secondDir = temp.newFolder()
        val secondStore = PersonalStore(JdbcLedger(File(secondDir, "personal.sqlite3")))
        val secondHistory = history(secondStore, secondDir)
        val old = identity(secondStore)
        val writer = secondHistory.load {}
        secondStore.transaction { adoptLibraryId(libraryId, LibraryId.new()) }
        assertEquals(HistoryRepository.SaveResult.FAILED, writer.save(result(old), false))
        assertNull(read(secondHistory, old))
        assertNull(secondStore.transaction { meta("history.results") })
    }

    @Test fun savedProofRequiresExactPersistedTextAndHeaderAndCurrentLibrary() {
        val dir = temp.newFolder()
        val store = PersonalStore(JdbcLedger(File(dir, "personal.sqlite3")))
        val history = history(store, dir)
        val identity = identity(store)
        assertEquals(HistoryRepository.SaveResult.SAVED, history.load {}.save(result(identity), false))
        val original = store.transaction { meta("history.results")!! }
        store.transaction {
            val changed = JSONObject(original)
            changed.getJSONObject(identity.lineId).put("content", "changed after save")
            setMeta("history.results", changed.toString())
        }
        assertNull(read(history, identity))
        store.transaction { setMeta("history.results", original) }
        assertEquals(text, read(history, identity)!!.getString("displayed"))
        store.transaction { adoptLibraryId(libraryId, LibraryId.new()) }
        assertNull(read(history, identity))
        assertNull(read(history, identity.copy(expectedLibraryId = store.libraryId.value)))
    }

    @Test fun preRenameReceiptKeyAndResultPrefixRemainReadable() {
        val dir = temp.newFolder()
        val store = PersonalStore(JdbcLedger(File(dir, "personal.sqlite3")))
        val history = history(store, dir)
        val identity = identity(store)
        assertEquals(HistoryRepository.SaveResult.SAVED, history.load {}.save(result(identity), false))
        val legacyLineId = WorkspaceDeliveryNaming.legacyResultLineId(identity.deliveryId)
        store.transaction {
            val header = JSONObject(meta("history.header")!!)
            header.remove(WorkspaceDeliveryNaming.RECEIPTS_KEY)
            header.put(WorkspaceDeliveryNaming.LEGACY_RECEIPTS_KEY, JSONArray(listOf(legacyLineId)))
            setMeta("history.header", header.toString())
            val results = JSONObject(meta("history.results")!!)
            val row = results.getJSONObject(identity.lineId)
            results.remove(identity.lineId)
            row.put("id", legacyLineId)
            results.put(legacyLineId, row)
            setMeta("history.results", results.toString())
        }
        assertEquals(text, read(history, identity)!!.getString("displayed"))
    }
}
