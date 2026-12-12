package com.mindtravel.reduction.checks.superagentruntime

import com.mindtravel.reduction.data.storage.sqlite.JdbcSqliteDatabase
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SettingsSaveRecord
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Store
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.ExecutorConfig
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SuperAgentSettings
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.policyVersion
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class SuperAgentStoreSettingsTest {
    @get:Rule val directory=TemporaryFolder()
    private fun file()=File(directory.root,"settings.sqlite")
    @Test fun savedVersionsKeepOrderedPolicyHashAndIndependentBlockRevisionsAfterReopening() {
        val settings=SuperAgentSettings.parse("""{"policy":{"sources":{"zeta":{"labels":{"10":"ten","2":"two","z":"last","a":"first"}},"alpha":{"allowed":[{"id":"alice"}]}}}}""")
        val hash=policyVersion(settings)
        Store(JdbcSqliteDatabase(file())).use { store ->
            assertEquals(SuperAgentSettings.parse("{}"),store.settings())
            assertEquals(0L,store.blockRevision("policy"))
            store.saveSettings(settings,SettingsSaveRecord("panel",hash,true,listOf("ticket"),"policy"))
            store.saveSettings(settings.copy(paused=true),SettingsSaveRecord(source="tool",block="pause"))
            assertEquals(1L,store.blockRevision("policy"));assertEquals(1L,store.blockRevision("pause"))
            assertEquals(0L,store.blockRevision("executor"))
            assertEquals(hash,policyVersion(store.settings()))
            assertEquals(listOf(2L,1L),store.settingsHistory().map { it.revision })
        }
        Store(JdbcSqliteDatabase(file())).use { store ->
            assertTrue(store.settings().paused)
            assertEquals(hash,policyVersion(store.settings()))
            val original=store.settingsHistory().last()
            assertEquals(hash,original.policyVersion);assertTrue(original.policyChanged)
            assertEquals(listOf("ticket"),original.notified);assertEquals("panel",original.source)
            assertEquals(settings.encode(),original.settings.encode())
        }
    }
    @Test fun blockCounterFailureRollsBackSnapshotAndCurrentPointer() {
        Store(JdbcSqliteDatabase(file())).use { store ->
            store.sql { it.execute("CREATE TRIGGER reject_revision BEFORE INSERT ON kv WHEN NEW.key='settings-block-revision:policy' BEGIN SELECT RAISE(FAIL,'counter failed'); END") }
            assertThrows(Exception::class.java) { store.saveSettings(SuperAgentSettings(paused=true),SettingsSaveRecord(block="policy")) }
            assertTrue(store.settingsHistory().isEmpty());assertNull(store.get("settings-revision"))
            assertFalse(store.settings().paused);assertEquals(0L,store.blockRevision("policy"))
            store.sql { it.execute("DROP TRIGGER reject_revision") }
            store.saveSettings(SuperAgentSettings(paused=true),SettingsSaveRecord(block="policy"))
            assertEquals(listOf(1L),store.settingsHistory().map { it.revision })
        }
    }
    @Test fun validationFailureAndOuterRollbackLeaveThePreviouslySavedVersion() {
        Store(JdbcSqliteDatabase(file())).use { store ->
            store.saveSettings(SuperAgentSettings())
            assertThrows(IllegalArgumentException::class.java) {
                store.saveSettings(SuperAgentSettings(executor=ExecutorConfig(maxWorkers=99)))
            }
            assertThrows(IllegalStateException::class.java) {
                store.atomic { store.saveSettings(SuperAgentSettings(paused=true),SettingsSaveRecord(block="pause"));error("abort") }
            }
            assertFalse(store.settings().paused);assertEquals(listOf(1L),store.settingsHistory().map { it.revision })
            assertEquals(0L,store.blockRevision("pause"))
        }
    }
    @Test fun concurrentSavesHaveDistinctAtomicRevisionsAndHistoryIsNewestFirst() {
        Store(JdbcSqliteDatabase(file())).use { store ->
            val workers=Executors.newFixedThreadPool(4)
            try {
                val saves=(1..12).map { index->workers.submit {
                    store.saveSettings(SuperAgentSettings(paused=index%2==0),SettingsSaveRecord(block="pause"))
                } }
                saves.forEach { it.get(4,TimeUnit.SECONDS) }
                assertEquals((12L downTo 1L).toList(),store.settingsHistory().map { it.revision })
                assertEquals(listOf(12L,11L),store.settingsHistory(2).map { it.revision })
                assertTrue(store.settingsHistory(0).isEmpty())
                assertEquals(12L,store.blockRevision("pause"))
                assertEquals(store.settingsHistory(1).single().settings,store.settings())
            } finally { workers.shutdownNow();assertTrue(workers.awaitTermination(3,TimeUnit.SECONDS)) }
        }
    }
}
