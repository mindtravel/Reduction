package com.mindtravel.reduction.plugin.harness.superagent.runtime

import com.ibm.icu.util.VersionInfo
import com.mindtravel.reduction.plugin.harness.superagent.runtime.infra.TextLimits
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class SuperAgentTextLimitsTest {
    private fun corpus()=JSONObject(requireNotNull(javaClass.getResourceAsStream("/superagent/text-conformance.json"))
        .bufferedReader().use{it.readText()})
    @Test fun nativeWordCountsMatchEveryActualPinnedIntlObservation() {
        val corpus=corpus()
        assertEquals("8c32a9dc5d72c033816c6a8110b37f40cf94fba4",corpus.getString("commit"))
        assertEquals("78.3",corpus.getString("icu"))
        assertEquals(78,VersionInfo.ICU_VERSION.major);assertEquals(3,VersionInfo.ICU_VERSION.minor)
        val rows=corpus.getJSONArray("rows");assertEquals(30,rows.length())
        for(index in 0 until rows.length()) {
            val row=rows.getJSONObject(index);val text=row.getString("text")
            assertEquals(row.getString("id"),row.getInt("words"),TextLimits.wordCount(text))
            if(row.getBoolean("imAccepted"))assertEquals(text,TextLimits.checkedImText(text))
            else assertThrows(IllegalArgumentException::class.java){TextLimits.checkedImText(text)}
        }
    }
    @Test fun concurrentSessionsDoNotShareMutableSegmentationState() {
        val rows=corpus().getJSONArray("rows")
        val pool=Executors.newFixedThreadPool(4)
        try {
            val jobs=(0 until 120).map { index->pool.submit {
                val row=rows.getJSONObject(index%rows.length())
                assertEquals(row.getInt("words"),TextLimits.wordCount(row.getString("text")))
            }}
            jobs.forEach{it.get(5,TimeUnit.SECONDS)}
        } finally {pool.shutdownNow();assertTrue(pool.awaitTermination(5,TimeUnit.SECONDS))}
    }
}
