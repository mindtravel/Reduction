package com.mindtravel.reduction.checks.application.feature.chat.data

import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.path

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.runtime.api.storage.LedgerConnection
import com.mindtravel.reduction.runtime.api.storage.LedgerSql
import com.mindtravel.reduction.runtime.api.materials.Card
import com.mindtravel.reduction.runtime.api.materials.CardId
import com.mindtravel.reduction.data.storage.library.PersonalStore
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CardDirectoryTest {
    @get:Rule val temporary = TemporaryFolder()

    private class Meter(val database: JdbcLedger, val jsonAvailable: Boolean = true) : LedgerConnection {
        var queries = 0
        var bytes = 0L
        fun reset() { queries = 0; bytes = 0 }
        override fun <T> transaction(work: (LedgerSql) -> T): T = database.transaction { db ->
            work(object : LedgerSql by db {
                override fun rows(sql: String, vararg values: String) =
                    super<LedgerSql>.rows(sql, *values)
                override fun scan(sql: String, vararg values: String, visit: (List<String>) -> Unit) {
                    queries++
                    if (jsonAvailable || sql != "PRAGMA function_list") db.scan(sql, *values) { row ->
                        bytes += row.sumOf { it.toByteArray().size }
                        visit(row)
                    }
                }
            })
        }
    }

    private fun repository(name: String, jsonAvailable: Boolean = true): Pair<CardRepository, Meter> {
        val directory = temporary.newFolder(name)
        val meter = Meter(JdbcLedger(File(directory,"personal.sqlite")),jsonAvailable)
        return CardRepository(PersonalStore(meter), File(directory,"cache")) to meter
    }

    private fun fullDirectory(repository: CardRepository) = repository.store.cards().map {
        CardRepository.Info(it.id.value,it.path,it.purpose,it.document.length,it.updatedAt)
    }.sortedByDescending { it.updatedAt }

    @Test fun listingAThousandCardsReadsOnlyDirectoryFieldsAcrossTheSqlCursor() {
        val (repository, meter) = repository("bulk")
        val document = "x".repeat(8192)
        repository.store.transaction {
            repeat(1000) { index ->
                put(Card(CardId(index.toString()), "同名", "目录", document, "用途", updatedAt = index.toLong() % 3))
            }
        }
        meter.reset()
        val previous = fullDirectory(repository)
        val fullQueries = meter.queries
        val fullBytes = meter.bytes
        meter.reset()
        assertEquals(previous, repository.list())
        assertTrue("directory SQL queries: " + meter.queries, meter.queries <= 3)
        assertTrue("directory bytes: " + meter.bytes, meter.bytes < fullBytes / 20)
        println("Directory for 1000 cards: queries $fullQueries -> " + meter.queries +
            ", UTF-8 result bytes $fullBytes -> " + meter.bytes)
    }

    @Test fun bothReadersPreserveUtf16LengthsPurposesIdentityOrderAndLibraryScope() {
        for (json in listOf(true,false)) {
            val (repository, _) = repository("unicode-$json",json)
            val documents = listOf("", "中\n文\t\"\\/", "🍵", "\u0000tail", "\\u0041", "a".repeat(32764) + "🍵".repeat(32000))
            repository.store.transaction {
                documents.forEachIndexed { index, body ->
                    val purpose = if (index == 5) "🍵用途\u0000" else "用途$index"
                    put(Card(CardId("id-$index"), "同名", "目录", body, purpose, updatedAt = 12))
                }
                deleteCard(CardId("id-1"))
            }
            val expected = fullDirectory(repository)
            repository.publishTaskLedger("📋", "账本")
            val listed = repository.list()
            assertEquals(expected, listed.drop(1))
            assertEquals("任务账本",listed.first().label)
            assertEquals(2,listed.first().chars)
            val (isolated, _) = repository("isolated-$json",json)
            isolated.store.transaction { put(Card(CardId("id-0"),"另一库", document = "abc", purpose = "独立用途")) }
            assertEquals(listOf("独立用途"),isolated.list().map { it.purpose })
            assertEquals(listed,repository.list())
        }
    }

    @Test fun missingOrInvalidLiveRowsStillFailTheDirectoryRead() {
        val damage = listOf(
            "DELETE FROM card_names",
            "DELETE FROM content_parts WHERE kind='card'",
            "UPDATE content_parts SET body='broken' WHERE kind='card'",
            "UPDATE attachments SET filename='../bad'"
        )
        damage.forEachIndexed { index, sql ->
            val (repository, meter) = repository("damaged-$index")
            repository.store.transaction {
                val id = CardId("id")
                put(Card(id,"卡",document = "body"))
                attach(id,"good.txt","text/plain","原件".byteInputStream())
            }
            meter.database.transaction { it.execute(sql) }
            assertThrows(Exception::class.java) { repository.store.cards() }
            assertThrows(Exception::class.java) { repository.list() }
        }
    }
}
