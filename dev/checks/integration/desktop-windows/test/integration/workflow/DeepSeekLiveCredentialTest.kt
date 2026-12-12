package com.mindtravel.reduction.checks.desktopwindows.integration.workflow

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DeepSeekLiveCredentialTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun selectsOnlyTheExplicitDeepSeekApiEntry() {
        val input = folder.newFile().apply { writeText("""{"other":{"type":"api","key":"other-test"},"deepseek":{"type":"api","key":"chosen-test"}}""") }
        assertEquals("chosen-test", DeepSeekLiveCredential.resolve(input.absolutePath, "unused-test"))
        assertEquals("explicit-test", DeepSeekLiveCredential.resolve(null, "explicit-test"))
    }

    @Test fun rejectsAnUnauthorizedSourceBeforeAnyRequest() {
        val input = folder.newFile()
        for (content in listOf("{}", """{"other":{"type":"api","key":"secret-test"}}""",
            """{"deepseek":{"type":"oauth","key":"secret-test"}}""", """{"deepseek":{"type":"api","key":" "}}""",
            """{"deepseek":{"type":"api","key":3}}""", """{"deepseek":{"type":"api","key":"secret-test"},"deepseek":{}}""",
            """{"deepseek":{"key":"secret-test"},broken""")) {
            input.writeText(content)
            val error = assertThrows(IllegalArgumentException::class.java) { DeepSeekLiveCredential.resolve(input.absolutePath, "unused-test") }
            assertFalse(error.toString().contains("secret-test"))
        }
        for (path in listOf("relative.json", File(folder.root, "missing.json").absolutePath)) {
            assertThrows(IllegalArgumentException::class.java) { DeepSeekLiveCredential.resolve(path, "unused-test") }
        }
        assertThrows(IllegalArgumentException::class.java) { DeepSeekLiveCredential.resolve(null, "") }
    }
}
