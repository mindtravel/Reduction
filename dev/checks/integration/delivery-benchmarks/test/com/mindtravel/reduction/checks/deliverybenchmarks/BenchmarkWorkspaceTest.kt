package com.mindtravel.reduction.checks.deliverybenchmarks

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class BenchmarkWorkspaceTest {
    @Test
    fun digestMatchesTheShellPipeline() {
        assumeTrue("sha256sum/xargs unavailable", shellHasDigestTools())
        val snapshot = Files.createTempDirectory("benchmark-digest-").toFile()
        try {
            write(snapshot, "a.txt", "alpha")
            write(snapshot, "nested/b.md", "beta\n")
            write(snapshot, "nested/deeper/c.bin", ByteArray(300) { it.toByte() })
            write(snapshot, "z", "last line\n")
            assertEquals(shellDigest(snapshot), WorkspaceSnapshots.digest(snapshot))
        } finally {
            snapshot.deleteRecursively()
        }
    }

    @Test
    fun refusesAWrongDigestBeforeAnythingIsBuilt() {
        val project = Files.createTempDirectory("benchmark-project-").toFile()
        try {
            val snapshot = File(project, "dev/local/delivery-benchmarks/workspaces/case").apply { mkdirs() }
            write(snapshot, "one.txt", "hello")
            val actual = WorkspaceSnapshots.digest(snapshot)
            val wrong = BenchmarkWorkspace(
                localPath = "dev/local/delivery-benchmarks/workspaces/case",
                sha256 = "0".repeat(64),
                files = 1,
                name = "ws",
                note = "",
            )
            val failure = assertThrows(IllegalArgumentException::class.java) {
                WorkspaceSnapshots.snapshot(project, wrong)
            }
            assertTrue(failure.message!!.contains(wrong.localPath))
            assertTrue(failure.message!!.contains("000000000000"))
            assertTrue(failure.message!!.contains(actual.take(12)))
        } finally {
            project.deleteRecursively()
        }
    }

    @Test
    fun refusesASnapshotOutsideTheLocalRoot() {
        val project = Files.createTempDirectory("benchmark-project-").toFile()
        try {
            val outside = File(project, "dev/outside/snapshot").apply { mkdirs() }
            write(outside, "x.txt", "x")
            val workspace = BenchmarkWorkspace(
                localPath = "dev/outside/snapshot",
                sha256 = WorkspaceSnapshots.digest(outside),
                files = 1,
                name = "ws",
                note = "",
            )
            val failure = assertThrows(IllegalArgumentException::class.java) {
                WorkspaceSnapshots.snapshot(project, workspace)
            }
            assertTrue(failure.message!!.contains("dev/local/delivery-benchmarks"))
        } finally {
            project.deleteRecursively()
        }
    }

    @Test
    fun copyLeavesTheSnapshotByteIdenticalAndKeepsItsAgentsFile() {
        val project = Files.createTempDirectory("benchmark-project-").toFile()
        try {
            val snapshot = File(project, "dev/local/delivery-benchmarks/workspaces/case").apply { mkdirs() }
            write(snapshot, "AGENTS.md", "custom workspace rules\n")
            write(snapshot, "docs/readme.md", "private notes\n")
            write(snapshot, "data.bin", ByteArray(512) { (it * 7).toByte() })
            val before = WorkspaceSnapshots.digest(snapshot)
            val workspace = File(project, "workspace")

            WorkspaceSnapshots.copyInto(snapshot, workspace)
            WorkspaceSnapshots.ensureAgents(workspace)

            assertEquals(before, WorkspaceSnapshots.digest(snapshot))
            assertEquals("custom workspace rules\n", File(workspace, "AGENTS.md").readText())
            assertEquals("private notes\n", File(workspace, "docs/readme.md").readText())
            assertArrayEquals(File(snapshot, "data.bin").readBytes(), File(workspace, "data.bin").readBytes())
        } finally {
            project.deleteRecursively()
        }
    }

    @Test
    fun casesFileKeepsExistingCasesAndAddsTheWorkspaceAndConversationCases() {
        val casesFile = File(requireNotNull(System.getProperty("deliveryBenchmarkCasesFile")))
        val cases = BenchmarkCases.read(casesFile)

        assertEquals(
            listOf("01-orca-research", "02-crypto-data-platform", "03-kaoyan-english-essays",
                "04-official-files-card", "05-talk-then-card", "06-sandbox-totals", "07-sandbox-ranges",
                "08-parallel-three-cards", "09-midway-change", "10-declared-deliverables", "11-answer-question",
                "12-search-source", "13-permission-readonly", "14-merged-two-sentences",
                "15-pointer-command", "15-pointer-question", "15-pointer-unrelated",
                "15-pointer-duplicate", "15-pointer-conflict", "15-pointer-statement",
                "15-pointer-undo-by-voice"),
            cases.map { it.id },
        )

        val task = cases[5]
        assertEquals("totals.py", task.program!!.entry)
        assertEquals("test_totals.py", task.program!!.tests)
        assertEquals(2, task.program!!.runs.size)
        assertTrue(cases[6].program!!.json)
        val root = Files.createTempDirectory("code-delivery").toFile()
        try {
            assertEquals(FailureCategory.DELIVERY, ProgramChecks.run(task, root)!!.category)
            write(root, "totals.py",
                "import sys\nrows = [line.strip().split(',') for line in sys.stdin if line.strip()]\n" +
                    "totals = {}\nfor kind, cents in rows[1:]: totals[kind] = totals.get(kind, 0) + int(cents)\n" +
                    "for kind in sorted(totals): print(f'{kind},{totals[kind]}')")
            write(root, "test_totals.py", "assert True\n")
            assertNull(ProgramChecks.run(task, root))
            write(root, "totals.py", "print('a,3\\nb,6')\n")
            assertEquals(FailureCategory.BEHAVIOR, ProgramChecks.run(task, root)!!.category)
            write(root, "test_totals.py", "assert False\n")
            assertEquals(FailureCategory.BEHAVIOR, ProgramChecks.run(task, root)!!.category)
        } finally {
            root.deleteRecursively()
        }

        val first = cases[0]
        assertEquals("small", first.tier)
        assertEquals("调研一个ai workflow软件orca，形成报告", first.request)
        assertNull(first.attachment)
        assertNull(first.workspace)

        val second = cases[1]
        assertEquals("large", second.tier)
        assertEquals("按附件完成调研产生报告", second.request)
        assertEquals("dev/local/delivery-benchmarks/inputs/crypto_data_platform.md", second.attachment!!.localPath)
        assertEquals("57b4562968cccd3c8a56967f3ff979592b927f1a028a30d925bfd9691d139367", second.attachment!!.sha256)
        assertNull(second.workspace)

        val third = cases[2]
        assertEquals("large", third.tier)
        assertEquals(
            "整理2005年以来的所有考研英语一小作文和大作文题目，然后对小作文和人大作文的题型进行总结吗？然后对照考纲给出查缺补漏建议吗",
            third.request,
        )
        assertNull(third.workspace)
        assertEquals("继续", third.questionReply)
        assertEquals("继续", first.questionReply)

        val fourth = cases[3]
        assertEquals("large", fourth.tier)
        assertEquals("汇总里面的资料写一个卡片", fourth.request)
        assertNotNull(fourth.workspace)
        assertEquals("dev/local/delivery-benchmarks/workspaces/official-files", fourth.workspace!!.localPath)
        assertEquals("b1162552375fcd324a16abfefd92beddbe158775ccd9dcb5d6e980f1a3e0cc11", fourth.workspace!!.sha256)
        assertEquals(482, fourth.workspace!!.files)
        assertEquals("实验室", fourth.workspace!!.name)

        val fifth = cases[4]
        assertEquals("small", fifth.tier)
        assertNull(fifth.request)
        assertEquals(7, fifth.turns.size)
        assertEquals("我们上次定的报销流程是怎样的？", fifth.turns[0].say)
        assertNull(fifth.turns[0].after)
        assertEquals("delivered", fifth.turns[6].after)
        assertEquals(5, fifth.confirmationTurn)
        assertEquals(listOf("报销流程"), fifth.cards.map { it.title })
        assertNull("Case 05 runs on the shipped dialogue prompt", fifth.promptDraft)
        assertTrue(fifth.note.contains("personal"))

        val pointerCases = cases.filter { it.id.startsWith("15-") }
        assertEquals(listOf("15-pointer-command", "15-pointer-question", "15-pointer-unrelated",
            "15-pointer-duplicate", "15-pointer-conflict", "15-pointer-statement",
            "15-pointer-undo-by-voice"), pointerCases.map { it.id })
        assertEquals(listOf(2, 2, 2, 2, 2, 2, 2), pointerCases.map { it.turns.first { turn -> turn.pointer != null }.pointer!!.block })
        assertTrue(pointerCases[1].expectCard!!.unchanged)
        assertEquals(2, pointerCases[1].expectCard!!.replyAboutParagraph)
        assertTrue(pointerCases[0].expectCard!!.replyUndo)
        assertTrue(pointerCases[5].expectCard!!.replyUndo)
        assertFalse(pointerCases[1].expectCard!!.replyUndo)
        assertTrue(pointerCases[6].expectCard!!.restored)
        assertEquals(2, pointerCases[6].turns.size)
        assertEquals("改回去", pointerCases[6].turns[1].say)
        assertEquals(listOf(1), pointerCases[3].expectCard!!.same)
        assertEquals(listOf(2), pointerCases[3].expectCard!!.shorter)
        assertEquals(3, pointerCases[4].turns.single().editAfterSay!!.block)
        assertEquals(pointerCases[4].turns.single().editAfterSay!!.text, pointerCases[4].expectCard!!.text[3])
    }

    private fun write(root: File, path: String, text: String) {
        val file = File(root, path)
        file.parentFile.mkdirs()
        file.writeText(text)
    }

    private fun write(root: File, path: String, bytes: ByteArray) {
        val file = File(root, path)
        file.parentFile.mkdirs()
        file.writeBytes(bytes)
    }

    private fun shellHasDigestTools(): Boolean = runCatching {
        val process = ProcessBuilder(
            "bash", "-c", "command -v sha256sum >/dev/null 2>&1 && command -v xargs >/dev/null 2>&1",
        ).start()
        process.waitFor() == 0
    }.getOrDefault(false)

    private fun shellDigest(snapshot: File): String {
        val root = snapshot.absolutePath.replace("\\", "\\\\").replace("\"", "\\\"")
        val process = ProcessBuilder(
            "bash", "-c",
            "cd \"$root\" && find . -type f -print0 | sort -z | xargs -0 sha256sum | sha256sum",
        ).apply { environment()["LC_ALL"] = "C" }.redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText().trim()
        check(process.waitFor() == 0) { "sha256 pipeline failed: $output" }
        return output.split(Regex("\\s+")).first()
    }
}
