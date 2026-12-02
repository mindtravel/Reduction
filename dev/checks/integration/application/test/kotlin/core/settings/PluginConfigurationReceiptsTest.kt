package com.mindtravel.reduction.checks.application.core.settings

import com.mindtravel.reduction.plugin.standard.settings.LibrarySettings

import com.mindtravel.reduction.runtime.loading.settings.PluginConfigurationReceipts
import com.mindtravel.reduction.runtime.loading.settings.PluginDiagnostics

import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PluginConfigurationReceiptsTest {
    @get:Rule val temporary=TemporaryFolder()
    private class Crash : Error("simulated process boundary")
    private fun events(log:DiagnosticLog)=log.traceIds().flatMap { trace -> log.readTrace(trace).let { rows ->
        (0 until rows.length()).map { i -> rows.getJSONObject(i).let { event -> JSONObject().put("eventType",event.getString("eventType"))
            .put("eventId",event.getString("eventId")).put("businessRefs",event.getJSONObject("businessRefs"))
            .put("dataRef",event.getJSONObject("dataRef")).put("data",JSONObject(log.readEvidence(event.getJSONObject("dataRef")).toString(Charsets.UTF_8))) } }
    } }
    @Test fun eachPostCommitCrashBoundaryReplaysOneSavedEventAndRetainsHistoricalReceipt() {
        for(boundary in listOf("committed","receipt","event_prepared","event_published")) {
            val owner=temporary.newFolder();val logFolder=temporary.newFolder();var log=DiagnosticLog(logFolder)
            val file=File(owner,"configuration.json").apply { writeText("{\"enabled\":false}") }
            val target=JSONObject().put("enabled",true).put("apiKey","must-not-enter-owner-receipts")
            val observed=PluginDiagnostics.configuration(log,"ext-fixture","enable",JSONObject().put("enabled",true))
            val interrupted=PluginConfigurationReceipts(owner,"fixture",{log}) { if(it==boundary)throw Crash() }
            try {
                assertThrows(Crash::class.java) { interrupted.write(observed,"enable",target.toString().toByteArray(),target,
                    read={file.readBytes()}) { file.writeText(target.toString()) } }
                assertTrue(JSONObject(file.readText()).getBoolean("enabled"))
                log.close();log=DiagnosticLog(logFolder)
                val recovered=PluginConfigurationReceipts(owner,"fixture",{log})
                recovered.recover { file.readBytes() };recovered.recover { file.readBytes() }
                val saved=events(log).filter { it.getString("eventType")=="plugin.configuration.saved" }
                assertEquals(boundary,1,saved.size)
                val first=saved.single()
                assertTrue(PluginConfigurationReceipts.businessEvidence(owner,first).getBoolean("verified"))
                val reference=first.getJSONObject("data").getJSONObject("businessReceipt")
                val receipt=File(owner,"plugin-configuration-receipts/v1/fixture/"+reference.getString("operationId")+"/receipts/"+reference.getString("receiptDigest")+".json")
                val original=receipt.readBytes()
                val second=JSONObject().put("enabled",false)
                recovered.write(PluginDiagnostics.configuration(log,"ext-fixture","enable",second),"enable",second.toString().toByteArray(),second,
                    read={file.readBytes()}) { file.writeText(second.toString()) }
                assertTrue(PluginConfigurationReceipts.businessEvidence(owner,first).getBoolean("verified"))
                assertArrayEquals(original,receipt.readBytes())
                assertFalse(File(owner,"plugin-configuration-receipts").walkTopDown().filter(File::isFile).any { it.readText().contains("must-not-enter-owner-receipts") })
                receipt.appendText("corrupted")
                assertFalse(PluginConfigurationReceipts.businessEvidence(owner,first).getBoolean("verified"))
            } finally { log.close() }
        }
    }
    @Test fun pendingBeforeWriteDoesNotBecomeCommittedWhenALaterOperationUsesTheSameValue() {
        val owner=temporary.newFolder();val log=DiagnosticLog(temporary.newFolder())
        val file=File(owner,"configuration.json").apply { writeText("{\"enabled\":false}") }
        val target=JSONObject().put("enabled",true)
        val observed=PluginDiagnostics.configuration(log,"ext-fixture","enable",target)
        try {
            val interrupted=PluginConfigurationReceipts(owner,"fixture",{log}) { if(it=="pending")throw Crash() }
            assertThrows(Crash::class.java) { interrupted.write(observed,"enable",target.toString().toByteArray(),target,
                read={file.readBytes()}) { error("Must not execute after injected crash") } }
            assertFalse(JSONObject(file.readText()).getBoolean("enabled"))
            val recovered=PluginConfigurationReceipts(owner,"fixture",{log})
            recovered.recover { file.readBytes() }
            assertEquals(1,events(log).count { it.getString("eventType")=="plugin.configuration.unknown" })
            recovered.write(PluginDiagnostics.configuration(log,"ext-fixture","enable",target),"enable",target.toString().toByteArray(),target,
                read={file.readBytes()}) { file.writeText(target.toString()) }
            recovered.recover { file.readBytes() }
            assertEquals(1,events(log).count { it.getString("eventType")=="plugin.configuration.unknown" })
            assertEquals(1,events(log).count { it.getString("eventType")=="plugin.configuration.saved" })
        } finally { log.close() }
    }
    @Test fun providerSelectionReceiptAndOutboxCommitTogetherAndOldVersionRemainsReadable() {
        val owner=temporary.newFolder();val log=DiagnosticLog(temporary.newFolder())
        val store=PersonalStore(JdbcLedger(File(owner,"library.sqlite3")))
        try {
            val interrupted=LibrarySettings(store,{log}) { if(it=="after_commit")throw Crash() }
            assertThrows(Crash::class.java) { interrupted.select("gaze","ext-first") }
            assertEquals("ext-first",store.preferences().portable["provider.gaze"])
            assertFalse(events(log).any { it.getString("eventType")=="plugin.configuration.saved" })
            val restored=LibrarySettings(store,{log})
            val first=events(log).single { it.getString("eventType")=="plugin.configuration.saved" }
            assertTrue(restored.configurationEvidence(first).getBoolean("verified"))
            restored.select("gaze","ext-second")
            assertEquals("ext-second",restored.selection("gaze"))
            assertTrue(restored.configurationEvidence(first).getBoolean("verified"))
            restored.drainConfigurationDiagnostics()
            assertEquals(2,events(log).count { it.getString("eventType")=="plugin.configuration.saved" })
            val rollback=LibrarySettings(store,{log}) { if(it=="before_commit")throw Crash() }
            assertThrows(Crash::class.java) { rollback.select("gaze","ext-never-committed") }
            assertEquals("ext-second",restored.selection("gaze"))
            LibrarySettings(store,{log}).drainConfigurationDiagnostics()
            assertEquals(2,events(log).count { it.getString("eventType")=="plugin.configuration.saved" })
        } finally { log.close() }
    }
}
