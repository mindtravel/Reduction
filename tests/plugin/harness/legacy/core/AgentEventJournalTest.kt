package com.mindtravel.reduction.feature.chat.model.tools

import com.mindtravel.reduction.legacy.core.tools.AgentEventJournal

import com.mindtravel.reduction.runtime.execution.StaffExecutionReceipt
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.util.Base64

class AgentEventJournalTest {
    private fun encode(text: String) = Base64.getEncoder().encodeToString(text.toByteArray())
    private fun frame(seq: Int, text: String) = "EVENT64 $seq ${encode(text)}"
    private val row = """{"type":"item.completed","item":{"type":"agent_message","text":"OK"}}"""

    @Test fun pollingDuplicatesDoNotReorderOrLoseRawDataAcrossRestarts() {
        val dir = Files.createTempDirectory("agent-events").toFile()
        try {
            val first = frame(1,row)
            val one = StaffExecutionReceipt.parse("STATE running\n$first\n$first\n")
            assertEquals(listOf(row), one.sourceEvents)
            val writer = AgentEventJournal(dir)
            writer.observe(9,one)
            val reader = AgentEventJournal(dir)
            assertEquals("9/1", reader.next(9).getJSONObject("event").getString("id"))
            assertTrue(runCatching { reader.acknowledge(9,2) }.isFailure)
            assertEquals(row, reader.next(9).getJSONObject("event").getString("value"))
            reader.acknowledge(9,1)
            val stderr = "first error\n=====RESULT FILE=====\n末行"
            val done = StaffExecutionReceipt.parse("STATE done 0\n$first\nSTDERR64 ${encode(stderr)}\n=====RESULT FILE=====\nDONE\ncmp ok\n=====IMAGE capture.png image/png=====\nAQID\n")
            writer.observe(9,done)
            writer.observe(9,done)
            reader.acknowledge(9,1)
            val reopened = AgentEventJournal(dir)
            assertEquals(stderr,reopened.next(9).getJSONObject("event").getString("value"))
            reopened.acknowledge(9,2)
            assertEquals("DONE\ncmp ok",reopened.next(9).getJSONObject("event").getString("value"))
            reopened.acknowledge(9,3)
            val artifact = reopened.next(9).getJSONObject("event")
            assertEquals("capture.png",artifact.getString("name"))
            assertTrue(artifact.getString("value").startsWith("sha256/"))
            assertFalse(artifact.has("data"))
            assertEquals("AQID", reopened.artifact(9,4).base64)
            reopened.acknowledge(9,4)
            assertEquals("terminal",reopened.next(9).getJSONObject("event").getString("kind"))
            reopened.acknowledge(9,5)
            assertFalse(AgentEventJournal(dir).next(9).has("event"))
        } finally { dir.deleteRecursively() }
    }

    @Test fun incompleteFrameIsDeferredAndUnnumberedOrInconsistentEventsAreRejected() {
        val bytes = "$row\npartial".toByteArray()
        assertEquals(listOf(row),StaffExecutionReceipt.parse("STATE running\n" + StaffExecutionReceipt.eventFrames(bytes,false)).sourceEvents)
        assertEquals(listOf(row,"partial"),StaffExecutionReceipt.parse("STATE done 1\n" + StaffExecutionReceipt.eventFrames(bytes,true)).sourceEvents)
        assertTrue(runCatching { StaffExecutionReceipt.parse("STATE running\n$row\n") }.isFailure)
        assertTrue(runCatching { StaffExecutionReceipt.parse("STATE done 0\n" + frame(1,row) + "\n$row") }.isFailure)
        assertTrue(runCatching { StaffExecutionReceipt.parse("STATE running\n" + frame(2,row)) }.isFailure)
        assertTrue(runCatching { StaffExecutionReceipt.parse("STATE done 0\n" + frame(1,row) + "\n" + frame(1,row+" ")) }.isFailure)
    }
}
