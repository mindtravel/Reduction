package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.app.desktopsuperagent.superagent.SenderFiles
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/** docs/plugin/harness/superagent-delivery.md WD06: a worker sends along a file it already has. */
class SenderFilesTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun aFileInTheWorkspaceFolderOrTheDraftDirectoryIsReadByteForByte() {
        val workspace = temporary.newFolder(); val draft = temporary.newFolder()
        val binary = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x00, 0xFF.toByte(), 0x10)
        File(workspace, "out").mkdirs(); File(workspace, "out/交付.zip").writeBytes(binary)
        File(draft, "草稿.md").writeText("草稿正文")
        val files = SenderFiles({ workspace }, draft)
        assertArrayEquals(binary, files.read("out/交付.zip"))
        assertArrayEquals(binary, files.read("/workspace/out/交付.zip"))
        assertArrayEquals("草稿正文".toByteArray(), files.read("草稿.md"))
        assertArrayEquals("草稿正文".toByteArray(), files.read(File(draft, "草稿.md").path))
    }

    @Test fun aPathThatIsMissingEmptyOutsideOrUnderInputIsRefusedWithItsReason() {
        val workspace = temporary.newFolder(); val draft = temporary.newFolder(); val outside = temporary.newFolder()
        File(outside, "secret.txt").writeText("secret")
        File(workspace, "empty.md").writeText("")
        Files.createSymbolicLink(File(workspace, "link.txt").toPath(), File(outside, "secret.txt").toPath())
        val files = SenderFiles({ workspace }, draft)
        fun refused(path: String, word: String) {
            val reason = runCatching { files.read(path) }.exceptionOrNull()
            assertTrue("$path should be refused, got $reason", reason is IllegalArgumentException && reason.message.orEmpty().contains(word))
        }
        refused("missing.md", "没有这个文件")
        refused("empty.md", "空的")
        refused("../" + outside.name + "/secret.txt", "工作区文件夹或草稿目录")
        refused(File(outside, "secret.txt").path, "工作区文件夹或草稿目录")
        refused("link.txt", "没有这个文件")
        refused("/input/attachments/a.pdf", "/input")
    }
}
