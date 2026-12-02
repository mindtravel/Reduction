package com.mindtravel.reduction.platform.android.feature.sync

import com.mindtravel.reduction.platform.android.sync.PhoneChiefQuestions
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PhoneChiefQuestionsTest {
    @get:Rule val directory = TemporaryFolder()

    private fun ack(question: JSONObject) = JSONObject().put("protocol","workspace-question")
        .put("received",question.getString("turn"))

    @Test fun retryKeepsFirstNonemptySource() {
        val queue = PhoneChiefQuestions(directory.root)
        fun save(context: String) = queue.save("paired","project","scope","turn","Which file?",context)
        save("")
        save("First complete request")
        save("Different attempt")
        save("")
        val seen = mutableListOf<String>()
        repeat(2) {
            queue.deliver("paired", { "scope" }) { question ->
                seen += question.getString("subjectContext")
                ack(question)
            }
        }
        assertEquals(listOf("First complete request"),seen)
    }

    @Test fun acknowledgementForOlderSnapshotKeepsNewContext() {
        val queue = PhoneChiefQuestions(directory.root)
        queue.save("paired","project","scope","turn","Which file?")
        queue.deliver("paired", { "scope" }) { question ->
            queue.save("paired","project","scope","turn","Which file?","Request with context")
            ack(question)
        }
        val seen = mutableListOf<String>()
        queue.deliver("paired", { "scope" }) { question ->
            seen += question.getString("subjectContext")
            ack(question)
        }
        assertEquals(listOf("Request with context"),seen)
    }
}
