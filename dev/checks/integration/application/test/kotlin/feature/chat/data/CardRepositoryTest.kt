package com.mindtravel.reduction.checks.application.feature.chat.data

import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.WorkflowPromptCards
import com.mindtravel.reduction.plugin.standard.cards.path
import com.mindtravel.reduction.data.storage.library.lifecycleRevision
import com.mindtravel.reduction.runtime.api.card.CardLinks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

class CardRepositoryTest {

    @Test
    fun taskLedgerHasAReservedIdentityAndPreservesNamesInTheUserCardStore() {
        val repository = cards()
        val names = listOf("任务账本", "Staff 任务", "worker 任务", "sub agent 任务")
        names.forEach { assertTrue(repository.save(it, "内容 $it")) }
        val id = CardRepository.TASK_LEDGER_ID
        repository.publishTaskLedger("<p>系统生成的任务</p>", "系统账本")
        assertEquals("<p>系统生成的任务</p>", repository.read(id))
        assertTrue(repository.isProgramCard(id))
        assertFalse(repository.save(id, "不能覆盖"))
        assertFalse(repository.delete(id))
        names.forEach {
            assertEquals("内容 $it", repository.read(it))
            assertFalse(repository.isProgramCard(it))
        }
        assertEquals(names.toSet() + id, repository.list().map { it.name }.toSet())
        assertEquals("任务账本", repository.list().single { it.name == id }.label)
        assertEquals(names.toSet(), repository.store.cards().map { it.path }.toSet())
    }

    @Test fun longBodySurvivesSaveEditorWriteAndSync() {
        val source = cards()
        val copy = cards()
        val full = "<!doctype html><html><body><pre>\n" + "文".repeat(60_000) + "END\n</pre></body></html>"
        assertTrue(source.save("长文",full))
        assertEquals(full,source.read("长文"))
        copy.store.transaction { replace(source.store.snapshot().copy(libraryId = libraryId)) }
        assertEquals(full,copy.read("长文"))
        val edited = full.replace("</pre>", "尾段\n</pre>")
        assertEquals("saved",saveEditor(source,"长文",edited))
        assertEquals(edited,source.read("长文"))
        copy.store.transaction { replace(source.store.snapshot().copy(libraryId = libraryId)) }
        assertEquals(edited,copy.read("长文"))
    }

    @Test fun renameEntryReportsExplicitOutcomesAndKeepsStableIdentityAndLinks() {
        val repository = cards()
        val path = "原目录/掌握"
        assertTrue(repository.save(path, "<!doctype html><html><body><p>旧版</p></body></html>", "用途"))
        val id = repository.idOf(path).value
        val first = repository.lifecycleRevision(id)
        val link = "<!doctype html><html><body><p><a href=\"#card=$path\">旧名</a></p></body></html>"
        assertTrue(repository.save("引用/其他", link))
        assertEquals("renamed", repository.rename(id, "新目录/掌握", first).status)
        assertEquals(id, repository.idOf("新目录/掌握").value)
        val renamed = repository.resolve(id)!!
        assertEquals("新目录/掌握", renamed.path)
        assertTrue(requireNotNull(repository.read(id)).contains("旧版"))
        assertEquals("<!doctype html><html><body><p>旧版</p></body></html>", repository.read(id))
        // A card link keeps the stable ID, and the old path still resolves to the same card.
        val linked = requireNotNull(repository.read("引用/其他"))
        assertTrue(linked.contains("#card=$id") && linked.contains("旧名"))
        assertEquals("#card=$id", CardLinks.href(id))
        assertEquals(id, repository.resolveLink(id))
        assertEquals(id, repository.resolveLink(path))
        assertEquals(id, repository.idOf("新目录/掌握").value)
        assertEquals("新目录/掌握", repository.renamedPathOf(path))
        assertEquals("新目录/掌握", repository.resolve(id)!!.path)
        org.junit.Assert.assertThrows(com.mindtravel.reduction.data.storage.library.CardLifecycleException::class.java) { repository.delete(id, first) }
        val current = repository.lifecycleRevision(id)
        // Repeating the old version is an explicit version conflict.
        val stale = repository.rename(id, "另一处/掌握", first)
        assertEquals("version_conflict", stale.status)
        assertEquals("新目录/掌握", repository.pathOf(id))
        // Reusing an occupied destination reports the existing card and leaves both cards untouched.
        assertTrue(repository.save("目的地/占用", "占位"))
        val occupiedId = repository.idOf("目的地/占用").value
        val conflict = repository.rename(id, "目的地/占用", current)
        assertEquals("path_conflict", conflict.status)
        assertEquals(occupiedId, conflict.existingCardId)
        assertEquals("目的地/占用", conflict.existingPath)
        assertEquals("占位", repository.read("目的地/占用"))
        assertEquals("新目录/掌握", repository.pathOf(id))
        // A missing name is explicit; a historical name tells the current name.
        assertEquals("not_found", repository.rename("不存在/卡", "别处/卡").status)
        val oldName = repository.rename(path, "别处/卡", current)
        assertEquals("not_found", oldName.status)
        assertEquals("新目录/掌握", oldName.renamedTo)
        // Built-in cards and prompt cards the agent may not touch are refused with a reason.
        assertTrue(repository.writeProgramCard("程序/卡片", "<p>程序</p>", "程序写入"))
        val program = repository.rename("程序/卡片", "别处/程序")
        assertEquals("forbidden", program.status)
        assertTrue(program.reason.orEmpty().isNotEmpty())
        assertEquals("forbidden", repository.rename(CardRepository.TASK_LEDGER_ID, "别处/ledger").status)
        assertTrue(repository.save("提示词/草稿/示例", "草稿"))
        val draftId = repository.idOf("提示词/草稿/示例").value
        val agent = repository.rename(draftId, "提示词/草稿/改名", repository.lifecycleRevision(draftId), WorkflowPromptCards.Writer.AGENT)
        assertEquals("forbidden", agent.status)
        assertTrue(agent.reason.orEmpty().contains("提示词"))
        assertEquals("提示词/草稿/示例", repository.pathOf(draftId))
        val user = repository.rename(draftId, "提示词/草稿/改名", repository.lifecycleRevision(draftId), WorkflowPromptCards.Writer.USER)
        assertEquals("renamed", user.status)
        assertEquals("提示词/草稿/改名", repository.pathOf(draftId))
        // Explicit delete and restore still use the stable ID.
        val moved = repository.resolve(id)!!
        assertTrue(repository.delete(id, repository.lifecycleRevision(id)))
        val entry = org.json.JSONArray(repository.trashListJson()).getJSONObject(0)
        assertEquals(setOf("trashId","id","path","deletedAt"),entry.keySet())
        assertEquals(id,entry.getString("id"))
        assertEquals(moved.path,entry.getString("path"))
        assertTrue(repository.restoreFromTrash(entry.getString("trashId")))
        assertFalse(repository.restoreFromTrash(entry.getString("trashId")))
        assertEquals(id,repository.idOf(moved.path).value)
        assertEquals("<!doctype html><html><body><p>旧版</p></body></html>",repository.read(id))
    }

    @Test fun editorSaveAndRenameAreIndependentRequests() {
        val repository = cards()
        fun write(action: String, vararg fields: Pair<String, String>): org.json.JSONObject {
            val request = org.json.JSONObject().put("scope", repository.cardWriteScope())
                .put("operationId", java.util.UUID.randomUUID().toString()).put("action", action)
            fields.forEach { (key, value) -> request.put(key, value) }
            return org.json.JSONObject(repository.submitCardWrite(request.toString()))
        }
        val created = write("create", "path" to "原目录/笔记", "content" to "原文")
        assertEquals("created", created.getString("status"))
        val id = created.getString("cardId")
        val revision = created.getString("revision")
        assertTrue(repository.save("新目录/占用", "另一张卡"))
        // Editor save no longer carries a path: renaming is the repository's one rename entry.
        val invalid = write("save", "cardId" to id, "revision" to revision, "path" to "新目录/占用", "content" to "不得借保存改名")
        assertEquals("invalid", invalid.getString("status"))
        val saved = write("save", "cardId" to id, "revision" to revision, "content" to "已保存的正文")
        assertEquals("saved", saved.getString("status"))
        assertEquals("原目录/笔记", repository.pathOf(id))
        assertTrue(requireNotNull(repository.read(id)).contains("已保存的正文"))
        val conflict = repository.rename(id, "新目录/占用", saved.getString("revision"))
        assertEquals("path_conflict", conflict.status)
        assertEquals("原目录/笔记", repository.pathOf(id))
        assertTrue(requireNotNull(repository.read(id)).contains("已保存的正文"))
        assertEquals("另一张卡", repository.read("新目录/占用"))
        // The rejected rename does not roll back the saved body; a later rename uses the saved version.
        val renamed = repository.rename(id, "新目录/移动", saved.getString("revision"))
        assertEquals("renamed", renamed.status)
        assertEquals(id, repository.idOf("新目录/移动").value)
        assertTrue(requireNotNull(repository.read(id)).contains("已保存的正文"))
    }

    @Test fun assistantRenameCanBeUndoneWhileAnOlderReplyUndoIsHiddenByTheNewVersion() {
        val repository = cards()
        val path = "原目录/报告"
        assertTrue(repository.save(path, "<!doctype html><body><p>旧正文</p></body></html>"))
        val id = repository.idOf(path).value
        val before = repository.resolve(id)!!
        // An assistant body edit has an undo entry tied to its resulting version.
        assertTrue(repository.save(id, "<!doctype html><body><p>改过</p></body></html>"))
        val edited = repository.resolve(id)!!
        repository.recordAssistantUndo(before, edited, "reply-1")
        val olderUndo = CardLinks.undo(id, path, before.lifecycleRevision())
        assertEquals(1, repository.availableUndos(listOf(olderUndo)).size)
        // A rename advances the lifecycle version, so the older reply entry is hidden by the existing rule.
        val renamed = repository.rename(id, "归档/报告", edited.lifecycleRevision())
        assertEquals("renamed", renamed.status)
        assertEquals(0, repository.availableUndos(listOf(olderUndo)).size)
        // The rename itself is recorded for the reply that performed it and restores the old path too.
        val afterRename = repository.resolve(id)!!
        repository.recordAssistantUndo(edited, afterRename, "reply-2")
        val renameUndo = CardLinks.undo(id, "归档/报告", edited.lifecycleRevision())
        assertEquals(1, repository.availableUndos(listOf(renameUndo)).size)
        val receipt = org.json.JSONObject(repository.undoCard(org.json.JSONObject().put("cardId", id)
            .put("beforeRevision", edited.lifecycleRevision())
            .put("operationId", java.util.UUID.randomUUID().toString()).toString()))
        assertEquals("saved", receipt.getString("status"))
        assertEquals("原目录/报告", repository.pathOf(id))
        assertTrue(requireNotNull(repository.read(id)).contains("改过"))
        assertEquals(0, repository.availableUndos(listOf(renameUndo)).size)
    }

    private fun cards() = testCards(Files.createTempDirectory("cards").toFile())

    private fun saveEditor(repository: CardRepository, reference: String, content: String): String {
        val request = org.json.JSONObject(repository.cardEditorSnapshot(repository.idOf(reference).value))
            .apply { remove("path"); remove("source"); remove("stamps") }
            .put("action","save").put("operationId",java.util.UUID.randomUUID().toString()).put("content",content)
        return org.json.JSONObject(repository.submitCardWrite(request.toString())).getString("status")
    }

    @Test
    fun severalCardsLiveSideBySide() {
        val cards = cards()
        cards.save("科研想法·检索", "a", purpose = "检索")
        cards.save("科研想法·评测", "b", purpose = "评测")
        cards.save("备忘", "c", purpose = "零碎待办")
        assertEquals(setOf("科研想法·检索", "科研想法·评测", "备忘"), cards.list().map { it.name }.toSet())
        assertEquals("b", cards.read("科研想法·评测"))
        assertEquals("评测", cards.list().first { it.name == "科研想法·评测" }.purpose)
    }

    @Test
    fun promptDirectoryIsOrderedByTypeAndFullNameAcrossBodyWrites() {
        val cards = cards()
        cards.save("B/前言", "草稿")
        cards.save("任务/Z", "已审", "任务")
        cards.writeProgramCard("计划", "旧待办", "待办")
        cards.save("A/后记", "初稿", "笔记")
        cards.save("任务/A", "已审", "任务")
        cards.writeProgramCard("Staff 任务", "旧记录", "任务进度")
        val expected = listOf(
            "- Staff 任务：任务进度", "- 计划：待办",
            "- A/后记：笔记", "- B/前言：（没有写用途）", "- 任务/A：任务", "- 任务/Z：任务"
        )
        assertEquals(expected, cards.promptDirectory().map { it.replace(Regex(" \\[.*?\\]："),"：") })

        cards.writeProgramCard("Staff 任务", "任务已完成，已交回报告", "任务进度")
        cards.writeProgramCard("计划", "新的待办和时间", "待办")
        assertEquals("saved", saveEditor(cards, "B/前言", "自动保存后的长正文"))
        assertEquals(expected, cards.promptDirectory().map { it.replace(Regex(" \\[.*?\\]："),"：") })
    }

    @Test
    fun promptDirectoryKeepsSharingScope() {
        val cards = cards()
        cards.save("个人/日记", "很长的正文", "私事")
        cards.save("资料/公开", "公开的正文", "资料")
        cards.save("任务/A", "已审", "任务")
        assertEquals(
            listOf("- 个人/日记：私事【整卡私密】", "- 任务/A：任务", "- 资料/公开：资料【直接公开】"),
            cards.promptDirectory().map { it.replace(Regex(" \\[.*?\\]："),"：") }
        )
    }

    @Test
    fun savingReplacesTheWholeCardAndCanChangeItsPurpose() {
        val cards = cards()
        cards.save("任务", "旧", purpose = "当前任务卡")
        cards.save("任务", "新")
        assertEquals("新", cards.read("任务"))
        assertEquals("a save without a purpose keeps it", "当前任务卡", cards.purpose("任务"))
        cards.save("任务", "新", purpose = "改了用途")
        assertEquals("改了用途", cards.purpose("任务"))
    }

    @Test
    fun theDirectoryCarriesPurposesNotText() {
        val cards = cards()
        cards.save("想法", "很长的正文……", purpose = "科研想法")
        val json = cards.directoryJson()
        assertTrue(json, json.contains("科研想法"))
        assertFalse(json.contains("很长的正文"))
    }

    @Test
    fun deletingRemovesOnlyThatCardAndItsPurpose() {
        val cards = cards()
        cards.save("a", "1", purpose = "甲")
        cards.save("b", "2", purpose = "乙")
        assertTrue(cards.delete("a"))
        assertFalse(cards.delete("a"))
        assertNull(cards.read("a"))
        assertEquals("", cards.purpose("a"))
        assertEquals(listOf("b"), cards.list().map { it.name })
    }

    @Test
    fun unusableNamesAreRefused() {
        val cards = cards()
        assertFalse(cards.save("", "x"))
        assertFalse(cards.save("两\n行", "x"))
        assertFalse(cards.save("长".repeat(61), "x"))
        // "/" only says which folder a card is shown in; it never reaches the file system.
        assertFalse(cards.save("../../etc/passwd", "x"))
    }

    @Test
    fun aCardTheProgramWritesCannotBeChangedByAnyoneElse() {
        val cards = cards()
        assertTrue(cards.writeProgramCard("任务记录", "原文一", "程序写入"))
        assertFalse(cards.save("任务记录", "改过的"))
        assertFalse(cards.delete("任务记录"))
        assertEquals("原文一", cards.read("任务记录"))

        // The program itself can go on writing it, and it is marked in the directory.
        assertTrue(cards.writeProgramCard("任务记录", "原文二", "程序写入"))
        assertEquals("原文二", cards.read("任务记录"))
        assertTrue(cards.directoryJson().contains("\"locked\":true"))
    }

    @Test
    fun everyWriteAndDeleteIsAnnounced() {
        val cards = cards()
        val changed = ArrayList<String>()
        cards.onChange = { changed += it }
        cards.save("备忘", "- 买电池", "零碎待办")
        val id = cards.idOf("备忘").value
        cards.delete("备忘")
        assertEquals(2, changed.size)
        val saved = org.json.JSONObject(changed[0]).getJSONObject(id)
        assertEquals(setOf("revision", "source"), saved.keySet())
        assertEquals(64, saved.getString("revision").length)
        assertEquals("self", saved.getJSONObject("source").getString("kind"))
        assertEquals("", org.json.JSONObject(changed[1]).getJSONObject(id).getString("revision"))
    }

    @Test
    fun aNameWithASlashPutsTheCardInAFolder() {
        val cards = cards()
        assertTrue(cards.save(" 产品需求 / 短期 ", "要做的", "近期要动手的"))
        assertEquals("要做的", cards.read("产品需求/短期"))
        assertEquals(listOf("产品需求/短期"), cards.list().map { it.name })
        assertFalse(cards.save("产品需求/", "x"))
        assertFalse(cards.save("/短期", "x"))
    }

    @Test
    fun picturesAndSoundAreKeptWhileACardRefersToThem() {
        val dir = Files.createTempDirectory("cards").toFile()
        val cards = testCards(dir)
        val picture = cards.saveMedia(byteArrayOf(1, 2, 3), "JPG")!!
        val sound = cards.saveMedia(byteArrayOf(4, 5), "m4a")!!
        assertEquals(null, cards.saveMedia(byteArrayOf(1), "exe"))
        assertEquals(null, cards.saveMedia(ByteArray(0), "png"))
        assertEquals(listOf<Byte>(1, 2, 3), cards.mediaFile(picture)!!.readBytes().toList())
        assertEquals(null, cards.mediaFile("../" + picture))
        assertEquals(null, cards.mediaFile("m000000000000.jpg"))

        // Old enough to be swept, were nothing referring to them.
        cards.save("相册", "![白板](media:$picture)\n\n![口述](media:$sound)")
        assertTrue(cards.mediaFile(picture) != null && cards.mediaFile(sound) != null)

        cards.save("相册", "![白板](media:$picture)")
        assertTrue(cards.mediaFile(picture) != null)
        assertTrue(cards.listAttachments("相册").any { it.filename == sound })
        cards.delete("相册")
        assertTrue(cards.store.snapshot().blobs.isEmpty())
    }

    @Test
    fun whatWasJustAddedIsNotSweptBeforeItsCardIsSaved() {
        val cards = cards()
        val fresh = cards.saveMedia(byteArrayOf(9), "png")!!
        cards.save("别的", "没有图")
        assertTrue(cards.mediaFile(fresh) != null)
    }

    @Test
    fun deletingAFolderTrashesEverythingBelowItInOneRetryableReceipt() {
        val cards = cards()
        assertTrue(cards.save("旧项目", "还是文件夹本身的一张卡"))
        assertTrue(cards.save("旧项目/需求", "需求正文"))
        assertTrue(cards.save("旧项目/资料/术语", "术语正文"))
        assertTrue(cards.save("工作区/x", "不能误删"))
        val operation = java.util.UUID.randomUUID().toString()

        val receipt = cards.deleteFolder("旧项目", operation)
        assertEquals("deleted-folder", receipt.getString("status"))
        assertEquals("旧项目", receipt.getString("folder"))
        assertEquals(3, receipt.getInt("count"))
        assertNull(cards.read("旧项目"))
        assertNull(cards.read("旧项目/需求"))
        assertNull(cards.read("旧项目/资料/术语"))
        assertEquals("不能误删", cards.read("工作区/x"))
        assertTrue(cards.list().none { it.name.startsWith("旧项目") })

        // The same operation ID returns the original receipt; the trash is not filled twice.
        assertEquals(receipt.toString(), cards.deleteFolder("旧项目", operation).toString())
        assertEquals(3, org.json.JSONArray(cards.trashListJson()).length())

        // Restoring one card brings its folder back; the rest can still be restored.
        val restored = org.json.JSONArray(cards.trashListJson()).let { list ->
            (0 until list.length()).map { list.getJSONObject(it) }
                .single { it.getString("path") == "旧项目/需求" }
        }
        assertTrue(cards.restoreFromTrash(restored.getString("trashId")))
        assertEquals("需求正文", cards.read("旧项目/需求"))
        assertTrue(cards.list().any { it.name == "旧项目/需求" })
        assertEquals(2, org.json.JSONArray(cards.trashListJson()).length())
    }

    @Test
    fun folderDeletionRejectsLockedEditingOrOutOfScopeWithoutDeletingAnything() {
        val cards = cards()
        assertTrue(cards.save("项目/保留", "保留正文"))
        assertTrue(cards.writeProgramCard("项目/计划", "程序写入", "待办"))

        val locked = cards.deleteFolder("项目", java.util.UUID.randomUUID().toString())
        assertEquals("locked", locked.getString("status"))
        assertEquals("程序写入", cards.read("项目/计划"))
        assertEquals("保留正文", cards.read("项目/保留"))

        assertTrue(cards.save("编辑/a", "未保存的是界面草稿，这里只报告打开的路径"))
        val editing = cards.deleteFolder("编辑", java.util.UUID.randomUUID().toString(), editing = "编辑/a")
        assertEquals("editing", editing.getString("status"))
        assertEquals("未保存的是界面草稿，这里只报告打开的路径", cards.read("编辑/a"))

        val outside = cards.deleteFolder("项目", java.util.UUID.randomUUID().toString(), writePrefix = "别的目录")
        assertEquals("outside_scope", outside.getString("status"))
        assertEquals("保留正文", cards.read("项目/保留"))
        assertEquals("程序写入", cards.read("项目/计划"))
        assertTrue(org.json.JSONArray(cards.trashListJson()).isEmpty())
    }

    @Test
    fun folderPrefixMatchingStopsAtTheDirectoryBoundary() {
        val cards = cards()
        assertTrue(cards.save("工作/一", "一"))
        assertTrue(cards.save("工作区/二", "二"))
        val receipt = cards.deleteFolder("工作", java.util.UUID.randomUUID().toString())
        assertEquals(1, receipt.getInt("count"))
        assertNull(cards.read("工作/一"))
        assertEquals("二", cards.read("工作区/二"))
    }

}
