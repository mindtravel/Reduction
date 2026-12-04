package com.mindtravel.reduction.platform.android

import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import com.mindtravel.reduction.plugin.standard.cards.privacy.CardExportSource
import com.mindtravel.reduction.plugin.standard.cards.privacy.PublicExportSnapshot
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.platform.android.web.CardExport
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipInputStream

/** Exercise the real MediaStore pending row and Android SQLite publication boundary. */
internal fun verifyCardExportCommit(context: Context): String {
    check(Build.VERSION.SDK_INT >= 30) { "MediaStore commit check requires API 30+" }
    val root = Files.createTempDirectory(context.cacheDir.toPath(), "card-commit-").toFile()
    val reports = JSONArray()
    val resolver = context.contentResolver
    val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
    fun pendingFiles() = context.cacheDir.list().orEmpty().filter { it.startsWith("card-") && it.endsWith(".zip") }.toSet()
    try {
        for (change in listOf("edit", "revoke")) for (before in listOf(true, false)) {
            val name = "commit-" + UUID.randomUUID().toString().take(12)
            val directory = "Commit-$name"
            val ref = "$directory/$name"
            val folder = File(root, name).apply { mkdirs() }
            val cards = CardRepository(com.mindtravel.reduction.data.storage.library.PersonalStore(
                com.mindtravel.reduction.platform.android.app.AndroidLedger(File(folder, "library.sqlite3"))), File(folder, "render"))
            val original = "<html><body><p>COMMIT_ORIGINAL_$name</p></body></html>"
            val id = cards.create(ref, original).value
            val filter = Bundle().apply {
                putString(ContentResolver.QUERY_ARG_SQL_SELECTION, MediaStore.Downloads.DISPLAY_NAME + " LIKE ?")
                putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, arrayOf("$name-%"))
                putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
            }
            fun downloads() = requireNotNull(resolver.query(collection,
                arrayOf(MediaStore.Downloads._ID, MediaStore.Downloads.IS_PENDING), filter, null)).use { cursor ->
                buildList { while (cursor.moveToNext()) add(cursor.getLong(0) to cursor.getInt(1)) }
            }
            fun assertPending() {
                val (row, pending) = downloads().single()
                check(pending == 1) { "download became public before the commit" }
                ZipInputStream(requireNotNull(resolver.openInputStream(ContentUris.withAppendedId(collection, row)))).use { zip ->
                    check(zip.nextEntry?.name == "card.pdf")
                    val pdf = zip.readBytes()
                    check(pdf.size > 4 && pdf.copyOfRange(0, 5).decodeToString() == "%PDF-")
                }
            }
            fun mutate() {
                if (change == "edit") check(cards.save(id, "CHANGED_AFTER_CAPTURE"))
                else cards.cardTransaction { setSharingPolicy(sharingPolicy().copy(privateRoots = setOf(directory))) }
            }
            val initialFiles = pendingFiles()
            val pool = Executors.newFixedThreadPool(2)
            val checked = CountDownLatch(1)
            val proceed = CountDownLatch(1)
            val attempted = CountDownLatch(1)
            val committed = CountDownLatch(1)
            val checks = AtomicInteger()
            try {
                val source = object : CardExportSource by cards {
                    override fun requireShareable(name: String) {
                        cards.requireShareable(name)
                        if (!before && checks.incrementAndGet() == 3) {
                            assertPending()
                            checked.countDown()
                            check(proceed.await(10, TimeUnit.SECONDS)) { "publication barrier timed out" }
                        }
                    }
                    override fun <T> commitPublicExport(snapshot: PublicExportSnapshot, publish: () -> T): T {
                        if (before) {
                            assertPending()
                            pool.submit { mutate() }.get(10, TimeUnit.SECONDS)
                        }
                        return cards.commitPublicExport(snapshot, publish)
                    }
                }
                if (before) {
                    val failure = runCatching { CardExport(context, source) { it }.save(ref, "zip") }.exceptionOrNull()
                    check(failure != null && (failure.message.orEmpty().contains("变化") || failure.message.orEmpty().contains("只能查看作者画面"))) {
                        "stale pending export should reject, got $failure"
                    }
                    check(downloads().isEmpty()) { "rejected export retained a MediaStore row" }
                    reports.put(JSONObject().put("scenario", "$change-before-commit").put("publicFiles", 0).put("pendingFiles", 0))
                } else {
                    val export = pool.submit<String> { CardExport(context, source) { it }.save(ref, "zip") }
                    check(checked.await(10, TimeUnit.SECONDS)) { "final check was not reached" }
                    val mutation = pool.submit {
                        attempted.countDown()
                        mutate()
                        committed.countDown()
                    }
                    check(attempted.await(10, TimeUnit.SECONDS))
                    check(!committed.await(300, TimeUnit.MILLISECONDS)) { "library changed after final check but before publication" }
                    assertPending()
                    proceed.countDown()
                    check(export.get(10, TimeUnit.SECONDS).startsWith("Download/"))
                    val (row, pending) = downloads().single()
                    check(pending == 0)
                    ZipInputStream(requireNotNull(resolver.openInputStream(ContentUris.withAppendedId(collection, row)))).use { zip ->
                        check(zip.nextEntry?.name == "card.pdf")
                        val pdf = zip.readBytes()
                        check(pdf.size > 4 && pdf.copyOfRange(0, 5).decodeToString() == "%PDF-")
                    }
                    mutation.get(10, TimeUnit.SECONDS)
                    if (change == "edit") check(cards.read(id) == "CHANGED_AFTER_CAPTURE") else check(cards.privateForSharing(id))
                    reports.put(JSONObject().put("scenario", "$change-during-commit").put("writerWaited", true)
                        .put("publicFiles", 1).put("pendingFiles", 0).put("originalBytesVerified", true))
                }
                check(pendingFiles() == initialFiles) { "export left a temporary ZIP" }
            } finally {
                proceed.countDown()
                pool.shutdownNow()
                check(pool.awaitTermination(10, TimeUnit.SECONDS))
                for ((row, _) in downloads()) resolver.delete(ContentUris.withAppendedId(collection, row), null, null)
            }
        }
        return JSONObject().put("schema", 1).put("contract", "android-card-export-commit").put("status", "passed")
            .put("scenarios", reports).toString()
    } finally { root.deleteRecursively() }
}
