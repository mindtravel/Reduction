package com.mindtravel.reduction.data.personal

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.runtime.api.materials.Card
import com.mindtravel.reduction.runtime.api.materials.CardId
import org.junit.Assert.assertTrue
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

    private fun measureSequential(store: PersonalStore, reads: Int): Measurement {
        val longest = AtomicLong()
        val began = System.nanoTime()
        repeat(reads) { index ->
            val before = System.nanoTime()
            if (index % 2 == 0) store.preferences() else store.cardDirectory()
            longest.accumulateAndGet((System.nanoTime() - before) / 1_000_000, ::maxOf)
        }
        return Measurement((System.nanoTime() - began) / 1_000_000, longest.get(), reads)
    }

    @Test fun readersOnly() {
        val store = open("readers-only.sqlite")
        seed(store)
        measureSequential(store, 1)
        val one = measureSequential(store, 60)
        val result = measure(store, readers = 8, readsPerReader = 60)
        println("READERS_ONLY singleMs=${one.wallMillis} wallMs=${result.wallMillis} longestMs=${result.longestMillis} reads=${result.calls}")
        // Old behaviour serialised the eight readers on the write lock, so they took about 8x one reader.
        assertTrue("eight readers took ${result.wallMillis} ms beside one reader's ${one.wallMillis} ms",
            result.wallMillis < one.wallMillis * 5)
    }

    @Test fun aReaderIsNotBlockedForTheDurationOfASlowReader() {
        val store = open("slow-reader.sqlite")
        seed(store)
        val holding = CountDownLatch(1)
        val release = CountDownLatch(1)
        val slow = Thread({
            store.transaction {
                preferences()
                holding.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
        }, "slow-personal-library-reader").apply { start() }
        try {
            assertTrue("slow reader did not start", holding.await(10, TimeUnit.SECONDS))
            val before = System.nanoTime()
            store.preferences()
            val elapsed = (System.nanoTime() - before) / 1_000_000
            println("FAST_READ_BESIDE_SLOW_READER ms=$elapsed")
            assertTrue("a reader waited ${elapsed} ms for a slow reader", elapsed < 750)
        } finally {
            release.countDown()
            slow.join()
        }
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
