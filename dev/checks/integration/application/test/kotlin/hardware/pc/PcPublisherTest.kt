package com.mindtravel.reduction.hardware.pc

import com.mindtravel.reduction.feature.chat.model.tools.LocalShell
import java.io.File
import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class PcPublisherTest {
    @Test
    fun readsEachStepAndVersion() {
        val header = "== 1.0.1 (1) -> 1.0.2 (2)"
        for ((marker, expected) in listOf("" to "准备", "== tests and lint" to "测试与 lint",
            "== build" to "构建", "== upload" to "上传", "== live check" to "线上校验")) {
            val data = PcPublisher.parse("$header\n$marker\nLOG_TAIL\noutput", 10)
            assertEquals(expected, data.getString("step"))
            assertEquals("1.0.2", data.getString("version"))
            assertTrue(data.getBoolean("active"))
        }
    }

    @Test
    fun exitCodeDeterminesOutcomeAndPreservesError() {
        for ((code, expected) in listOf(0 to "完成", 17 to "失败")) {
            val data = PcPublisher.parse("LOG_TAIL\noriginal message\nPUBLISH_EXIT $code\n", 1)
            assertFalse(data.getBoolean("active"))
            assertEquals(expected, data.getString("step"))
            assertTrue(data.getString("log").contains("original message"))
        }
    }

    @Test
    fun secondLauncherCannotTruncateRunningLog() {
        val home = Files.createTempDirectory("publish-test").toFile()
        val project = File(home, "example's project")
        val script = File(project, "dev/release/channels.sh")
        val legacy = File(project, "tools/release/channels.sh")
        val release = File(project, "finish")
        val profile = PcProfile("host", user = "user")
        val shell = LocalShell(home)
        val command = PcPublisher.launchCommand("~/example's project")
        try {
            script.parentFile.mkdirs()
            legacy.parentFile.mkdirs()
            legacy.writeText("exit 22\n")
            script.writeText("[ \"\$1\" = internal ] || exit 22\nfor i in {1..100}; do [ -f finish ] && exit 17; sleep 0.1; done\n")
            assertEquals("STARTED", shell.exec(profile, command).trim())
            assertEquals(PcPublisher.BUSY, shell.exec(profile, command).trim())
        } finally {
            release.createNewFile()
            val output = awaitExit(home)
            home.deleteRecursively()
            assertTrue(output, output.contains("PUBLISH_EXIT 17"))
        }
    }

    @Test
    fun legacyCheckoutStillStartsItsInternalBuild() {
        val home = Files.createTempDirectory("publish-legacy").toFile()
        val project = File(home, "legacy project")
        val script = File(project, "tools/release/channels.sh")
        try {
            script.parentFile.mkdirs()
            script.writeText("[ \"\$1\" = internal ] || exit 22\nprintf 'legacy checkout\\n'\n")
            val shell = LocalShell(home)
            val profile = PcProfile("host", user = "user")
            assertEquals("STARTED", shell.exec(profile, PcPublisher.launchCommand(project.path)).trim())
            val output = awaitExit(home)
            assertTrue(output, output.contains("legacy checkout"))
            assertTrue(output, output.contains("PUBLISH_EXIT 0"))
        } finally {
            home.deleteRecursively()
        }
    }

    private fun awaitExit(home: File): String {
        val log = File(home, "reduction-agents/logs/publish.log")
        val deadline = System.nanoTime() + 3_000_000_000L
        do {
            val output = if (log.isFile) log.readText() else ""
            if (output.contains("PUBLISH_EXIT") || System.nanoTime() >= deadline) return output
            Thread.sleep(20)
        } while (true)
    }
}
