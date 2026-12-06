package com.mindtravel.reduction.data.personal

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.runtime.api.materials.Card
import com.mindtravel.reduction.runtime.api.materials.CardId
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Measures how personal-library readers contend for the store. Every reader opens a real
 * SQLite file in a temp directory and performs read-only transactions only.
 */
class PersonalStoreConcurrencyTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun open(name: String) = PersonalStore(JdbcLedger(File(temporary.root, name)))

    private fun seed(store: PersonalStore) {
        store.transaction {
            put(Card(CardId.new(), "设置", document = "用于读取的卡片"))
            for (index in 0 until 400) {
                put(Card(CardId.new(), "卡片 $index", "批量", document = "正文 $index", purpose = "压力"))
            }
        }
    }

    private data class Measurement(val wallMillis: Long, val longestMillis: Long, val calls: Int)

    private fun measure(store: PersonalStore, readers: Int, readsPerReader: Int,
                        beside: (() -> Unit)? = null): Measurement {
        val executor = Executors.newFixedThreadPool(readers + if (beside == null) 0 else 1)
        val ready = CountDownLatch(readers + if (beside == null) 0 else 1)
        val start = CountDownLatch(1)
        val longest = AtomicLong()
        val calls = AtomicLong()
        val writerStop = java.util.concurrent.atomic.AtomicBoolean(false)
        val futures = (0 until readers).map { reader ->
            executor.submit {
                ready.countDown()
                start.await()
                repeat(readsPerReader) { index ->
                    val before = System.nanoTime()
                    if (index % 2 == 0) store.preferences() else store.cardDirectory()
                    val elapsed = (System.nanoTime() - before) / 1_000_000
                    calls.incrementAndGet()
                    longest.accumulateAndGet(elapsed, ::maxOf)
                }
            }
        }
        val writer = beside?.let {
            executor.submit {
                ready.countDown()
                start.await()
                while (!writerStop.get()) {
                    it()
                    Thread.sleep(3)
                }
            }
        }
        ready.await()
        val began = System.nanoTime()
        start.countDown()
        futures.forEach { it.get(120, TimeUnit.SECONDS) }
        writerStop.set(true)
        writer?.get(120, TimeUnit.SECONDS)
        val wall = (System.nanoTime() - began) / 1_000_000
        executor.shutdownNow()
        return Measurement(wall, longest.get(), calls.get().toInt())
    }

    @Test fun readersOnly() {
        val store = open("readers-only.sqlite")
        seed(store)
        val result = measure(store, readers = 8, readsPerReader = 60)
        println("READERS_ONLY wallMs=${result.wallMillis} longestMs=${result.longestMillis} reads=${result.calls}")
    }

    @Test fun readersBesideOneWriter() {
        val store = open("readers-with-writer.sqlite")
        seed(store)
        var written = 0
        val id = CardId.new()
        val result = measure(store, readers = 8, readsPerReader = 60) {
            store.transaction {
                put(Card(id, "写入卡片", document = "第 ${written++} 次写入"))
            }
        }
        println("READERS_WITH_WRITER wallMs=${result.wallMillis} longestMs=${result.longestMillis} reads=${result.calls} writes=$written")
    }
}
