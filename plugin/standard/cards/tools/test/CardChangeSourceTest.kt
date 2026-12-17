package com.mindtravel.reduction.plugin.standard.cards.tools

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.plugin.standard.cards.CardChangeSource
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.format.CardExportRoutes
import com.mindtravel.reduction.plugin.standard.cards.privacy.PublicCardPrivacy
import com.mindtravel.reduction.runtime.api.cards.CardPageSlicer
import com.mindtravel.reduction.runtime.api.prompt.PromptCatalog
import com.mindtravel.reduction.runtime.api.prompt.PromptResource
import com.mindtravel.reduction.runtime.api.workflow.WorkspacePermission
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.permissions.WorkspaceDirectoryGrants
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class CardChangeSourceTest {
    private inner class Fixture(val taskTitle: String? = null) {
        val folder: File = Files.createTempDirectory("card-change-source-").toFile()
        val cards = CardRepository(PersonalStore(JdbcLedger(File(folder, "personal.sqlite3"))), folder)
        val settings = object : WorkspaceDirectoryGrants {
            override val agentDirectories = listOf(AgentDirectory(folder.path, WorkspacePermission.WRITE, projectId = "personal"))
        }
        private val privacy = PublicCardPrivacy({ "[]" }, emptyMap(), { "remove" })
        val files = CardFileOperations(cards, File(folder, "exports"), privacy, CardExportRoutes.Host.WINDOWS,
            { _, _ -> "" }, { File(it) }, { _, _ -> false }, object : CardPageSlicer {
                override fun pageCount(file: File) = 1
                override fun slice(file: File, page: Int, heightPx: Int): ByteArray? = null
            })
        val tool = CardTool(cards, files, settings, null, prompts(), folder, { it })
        fun close() = folder.deleteRecursively()
    }

    private fun prompts() = object : PromptCatalog {
        override fun resource(id: String) = PromptResource.text(id, "")
        override fun assistant(supplement: PromptResource?, canDelegate: Boolean) = emptyList<PromptResource>()
        override fun render(parts: List<PromptResource>, separator: String, body: (PromptResource) -> String) =
            parts.joinToString(separator, transform = body)
    }

    private val body = "<!doctype html><html><body><p>第一段</p></body></html>"

    private fun sourceOf(fixture: Fixture, id: String): JSONObject =
        JSONObject(fixture.cards.cardEditorSnapshot(id)).getJSONObject("source")

    @Test fun editorSaveAndSyncDeviceCarryOnlyKindAndShortLabel() {
        val f = Fixture()
        try {
            val events = mutableListOf<String>()
            f.cards.onChange = { events += it }
            val id = f.cards.create("卡片", body).value
            val entry = JSONObject(events.single()).getJSONObject(id)
            assertEquals(setOf("revision", "source"), entry.keySet())
            val source = entry.getJSONObject("source")
            assertEquals(setOf("kind"), source.keySet())
            assertEquals("self", source.getString("kind"))
            assertEquals(source.toString(), sourceOf(f, id).toString())

            events.clear()
            f.cards.recordChangeSource(listOf(id), CardChangeSource.device("我的手机名称很长很长很长很长很长很长超过二十个字"))
            val device = sourceOf(f, id)
            assertEquals("device", device.getString("kind"))
            assertEquals(20, device.getString("label").codePointCount(0, device.getString("label").length))
            assertEquals(setOf("kind", "label"), device.keySet())

            assertFalse(JSONObject(f.cards.cardEditorSnapshot(id)).getJSONObject("source").has("body"))
        } finally { f.close() }
    }

    @Test fun assistantToolEditUsesTaskTitleTruncatedToTwentyCharacters() {
        val title = "整理这次旅行资料和照片并制作一张完整的回顾卡片"
        val f = Fixture(title)
        try {
            val events = mutableListOf<String>()
            f.cards.onChange = { events += it }
            val id = f.cards.create("卡片", body).value
            events.clear()
            val ref = f.cards.pointerRef(id, 1)!!
            f.cards.withChangeSource(CardChangeSource.assistant(title)) {
                f.tool.execute(JSONObject().put("card", id).put("do", JSONObject().put("ref", ref).put("text", "改过")).toString())
            }
            val source = JSONObject(events.single()).getJSONObject(id).getJSONObject("source")
            assertEquals("assistant", source.getString("kind"))
            assertEquals(setOf("kind", "label"), source.keySet())
            assertEquals(20, source.getString("label").codePointCount(0, source.getString("label").length))
            assertEquals(title.codePoints().limit(20).toArray().let { String(it, 0, it.size) }, source.getString("label"))
            assertEquals(source.toString(), sourceOf(f, id).toString())
            assertFalse(source.has("body"))
            assertFalse(source.has("path"))
        } finally { f.close() }
    }

    @Test fun assistantGeneratedCardAndRenameAndMoveFolderCarryTaskTitle() {
        val title = "整理这次旅行资料和照片并制作一张完整的回顾卡片"
        val short = title.codePoints().limit(20).toArray().let { String(it, 0, it.size) }
        val f = Fixture(title)
        try {
            val events = mutableListOf<String>()
            f.cards.onChange = { events += it }
            f.cards.withChangeSource(CardChangeSource.assistant(title)) {
                f.cards.writeProgramCard("程序/卡片", "<p>生成</p>", "生成内容")
            }
            val generated = JSONObject(events.last()).getJSONObject("程序/卡片").getJSONObject("source")
            assertEquals("assistant", generated.getString("kind"))
            assertEquals(short, generated.getString("label"))

            val id = f.cards.create("卡片", body).value
            val revision = f.cards.lifecycleRevision(id)
            events.clear()
            f.cards.withChangeSource(CardChangeSource.assistant(title)) {
                f.tool.execute(JSONObject().put("card", id)
                    .put("do", JSONObject().put("rename", "新名字").put("revision", revision)).toString())
            }
            val renamed = JSONObject(events.last()).getJSONObject(id).getJSONObject("source")
            assertEquals("assistant", renamed.getString("kind"))
            assertEquals(short, renamed.getString("label"))

            val movedRevision = f.cards.lifecycleRevision(id)
            events.clear()
            f.cards.withChangeSource(CardChangeSource.assistant(title)) {
                f.tool.execute(JSONObject().put("card", id)
                    .put("do", JSONObject().put("moveFolder", "文件夹").put("revision", movedRevision)).toString())
            }
            val moved = JSONObject(events.last()).getJSONObject(id).getJSONObject("source")
            assertEquals("assistant", moved.getString("kind"))
            assertEquals(short, moved.getString("label"))
            assertEquals("文件夹/新名字", f.cards.pathOf(id))
        } finally { f.close() }
    }

    @Test fun importToolWriteCarriesImportKindWithoutLabel() {
        val f = Fixture()
        try {
            File(f.folder, "mounts.json").writeText(JSONObject().put("Work", f.folder.path).toString())
            val mounts = CardSources(File(f.folder, "mounts.json"))
            File(f.folder, "导入.md").writeText("# 导入标题\n正文")
            val tool = CardTool(f.cards, f.files, f.settings, mounts, prompts(), f.folder, { it })
            val id = f.cards.create("Work/导入卡", body).value
            val events = mutableListOf<String>()
            f.cards.onChange = { events += it }
            val revision = f.cards.lifecycleRevision(id)
            val result = tool.execute(JSONObject().put("card", id)
                .put("do", JSONObject().put("importMarkdown", "导入.md").put("source", "Work").put("revision", revision)).toString())
            assertEquals("已导入 CARD", result)
            val source = JSONObject(events.last()).getJSONObject(id).getJSONObject("source")
            assertEquals("import", source.getString("kind"))
            assertEquals(setOf("kind"), source.keySet())
            assertEquals(source.toString(), sourceOf(f, id).toString())
            assertTrue(f.cards.read(id).orEmpty().contains("导入标题"))
        } finally { f.close() }
    }
}
