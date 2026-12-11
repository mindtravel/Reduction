package com.mindtravel.reduction.data.personal

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.runtime.api.materials.Card
import com.mindtravel.reduction.runtime.api.materials.CardId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Snapshot and upgrade behaviour when readers and writers overlap. */
class PersonalStoreSnapshotTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun store() = PersonalStore(JdbcLedger(File(temporary.root, "personal.sqlite3")))

    @Test fun aReadTransactionKeepsOneSnapshotWhileAWriterCommits() {
        val store = store()
        val id = CardId.new()
        store.writeTransaction { put(Card(id, "快照", document = "第一版")) }
        val read = CountDownLatch(1)
        val write = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val seen = executor.submit<Pair<String?, String?>> {
                store.transaction {
                    val first = card(id)?.document
                    read.countDown()
                    assertTrue(write.await(10, TimeUnit.SECONDS))
                    first to card(id)?.document
                }
            }
            assertTrue(read.await(10, TimeUnit.SECONDS))
            executor.submit {
                store.writeTransaction { put(Card(id, "快照", document = "第二版")) }
                write.countDown()
            }.get(10, TimeUnit.SECONDS)
            assertEquals("第一版" to "第一版", seen.get(10, TimeUnit.SECONDS))
            assertEquals("第二版", store.card(id)?.document)
        } finally {
            write.countDown()
            executor.shutdownNow()
        }
    }

    @Test fun readThenWriteRetriesAfterAConcurrentCommitAndObservesOnce() {
        val first = store()
        val second = store()
        val id = CardId.new()
        first.writeTransaction { put(Card(id, "并发", document = "v0")) }
        val observed = AtomicInteger()
        first.observe { observed.incrementAndGet() }
        val attempts = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val read = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val writer = executor.submit {
                first.transaction {
                    val before = checkNotNull(card(id)).document
                    attempts.add(before)
                    if (attempts.size == 1) {
                        read.countDown()
                        assertTrue(proceed.await(10, TimeUnit.SECONDS))
                    }
                    put(Card(id, "并发", document = before + "+first"))
                }
            }
            assertTrue(read.await(10, TimeUnit.SECONDS))
            executor.submit { second.writeTransaction { put(Card(id, "并发", document = "v10")) } }.get(10, TimeUnit.SECONDS)
            proceed.countDown()
            writer.get(10, TimeUnit.SECONDS)
            assertEquals(listOf("v0", "v10"), attempts.toList())
            assertEquals("v10+first", first.card(id)?.document)
            assertEquals(1, observed.get())
        } finally {
            proceed.countDown()
            executor.shutdownNow()
        }
    }

    @Test fun twoWritersBothSucceed() {
        val store = store()
        val started = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val writes = listOf("left", "right").map { key ->
                executor.submit {
                    started.await()
                    store.transaction { setMeta(key, key) }
                }
            }
            started.countDown()
            writes.forEach { it.get(10, TimeUnit.SECONDS) }
            assertEquals("left", store.transaction { meta("left") })
            assertEquals("right", store.transaction { meta("right") })
        } finally {
            executor.shutdownNow()
        }
    }
}
