package com.mindtravel.reduction.checks.desktopwindows.host

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.runtime.api.materials.Card
import com.mindtravel.reduction.runtime.api.materials.CardId
import com.mindtravel.reduction.data.storage.library.PersonalStore
import org.json.JSONObject
import java.io.File
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

internal fun verifyWindowsLibraryRecovery(temp: File) {
    val root = File(temp,"sqlite-activation").apply { mkdir() }
    val data = File(root,"data").apply { mkdir() }
    val journal = File(root,"pending").apply { mkdir() }
    val db = File(data,"personal.sqlite3")
    val session = UUID.randomUUID().toString()
    fun run(action:String) = com.mindtravel.reduction.app.desktophost.host.LibraryRecovery.main(arrayOf(action,db.path,journal.path,session))
    fun sql(work: (java.sql.Statement) -> Unit) = DriverManager.getConnection("jdbc:sqlite:" + db.path).use {
        it.createStatement().use(work)
    }
    val receipt = File(journal,"personal-library.json")
    run("prepare")
    check(!db.exists() && !receipt.exists())
    val current = PersonalStore(JdbcLedger(db))
    val id = CardId.new()
    val original = ByteArray(98311) { (it % 251).toByte() }
    current.transaction { put(Card(id,"before","","before document")) }
    val attachment = current.attach(id,"original.bin","application/octet-stream",original.inputStream())
    for (oldSchema in listOf(1,2)) {
        sql { it.execute("PRAGMA user_version=$oldSchema") }
        val oldBytes = db.readBytes()
        val failure = runCatching { run("prepare") }.exceptionOrNull()
        check(failure?.message?.contains("ConversionRequired") == true)
        check(db.readBytes().contentEquals(oldBytes) && !receipt.exists() && !File(data,"personal-library-recovery").exists())
    }
    sql { it.execute("PRAGMA user_version=${PersonalStore.CURRENT_SCHEMA_VERSION}"); it.execute("PRAGMA journal_mode=WAL") }
    run("prepare")
    run("prepare")
    val saved = JSONObject(receipt.readText())
    val copies = File(saved.getString("copies"))
    val before = File(copies,"before.sqlite3")
    val next = PersonalStore(JdbcLedger(db))
    check(next.libraryId == current.libraryId)
    val editor = CardRepository(next, File(data, ".cards-render"))
    val candidateScope = editor.cardWriteScope()
    val pending = JSONObject().put("scope", candidateScope).put("operationId", UUID.randomUUID().toString())
        .put("action", "create").put("path", "card made during activation").put("content", "candidate card")
    val created = JSONObject(editor.submitCardWrite(pending.toString()))
    check(created.getString("status") == "created")
    next.transaction { put(checkNotNull(card(id)).copy(document="forward edit")) }
    // A real competing connection holds an uncommitted edit while rollback starts.
    DriverManager.getConnection("jdbc:sqlite:" + db.path).use { writer ->
        writer.createStatement().use {
            it.execute("BEGIN IMMEDIATE")
            writer.prepareStatement("UPDATE card_names SET title=? WHERE id=?").use { update ->
                update.setString(1,"concurrent edit"); update.setString(2,id.value); update.executeUpdate()
            }
            val restoring = CompletableFuture.runAsync { run("restore") }
            try {
                try { restoring.get(150,TimeUnit.MILLISECONDS); error("Rollback passed an active writer") }
                catch (_:java.util.concurrent.TimeoutException) {}
            } finally { it.execute("COMMIT"); writer.close() }
            restoring.get(15,TimeUnit.SECONDS)
        }
    }
    val archiveFile = File(copies,JSONObject(File(copies,"candidate.json").readText()).getString("file"))
    val duplicate = File(root,"check.sqlite3")
    archiveFile.copyTo(duplicate)
    val archive = PersonalStore(JdbcLedger(duplicate))
    val restoredScope = editor.cardWriteScope()
    check(restoredScope != candidateScope && editor.cardEditorSnapshot(created.getString("cardId")).isEmpty())
    check(JSONObject(editor.submitCardWrite(pending.toString())).getString("status") == "scope_changed")
    val card = checkNotNull(archive.card(id))
    check(card.title == "concurrent edit" && card.document == "forward edit" && card.attachments.single() == attachment)
    check(archive.openOriginal(attachment.id).use { it.readBytes() }.contentEquals(original))
    sql {
        it.executeQuery("PRAGMA user_version").use { v -> check(v.next() && v.getInt(1)==PersonalStore.CURRENT_SCHEMA_VERSION) }
        it.executeQuery("SELECT title FROM card_names").use { rows -> check(rows.next() && rows.getString(1)=="before") }
        it.execute("UPDATE card_names SET title='new edit after restoration'")
    }
    run("restore")
    check(editor.cardWriteScope() == restoredScope)
    sql { it.executeQuery("SELECT title FROM card_names").use { rows -> check(rows.next() && rows.getString(1)=="new edit after restoration") } }
    run("finish")
    check(before.isFile && archiveFile.isFile)
    println("PASS current-schema checkpoint, rejected old formats, WAL writer serialization, originals, preserved candidate and later edits")
}
