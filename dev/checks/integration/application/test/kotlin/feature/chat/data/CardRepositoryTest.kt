package com.mindtravel.reduction.checks.application.feature.chat.data

import com.mindtravel.reduction.plugin.standard.cards.CardPatch
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.path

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

    @Test fun longBodySurvivesSaveEditorWritePatchAndSync() {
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
        source.patch("*** Update Card: 长文\n@@\n-尾段\n+最后一段\n")
        // CardPatch terminates the resulting document with one newline.
        val patched = edited.replace("尾段","最后一段") + "\n"
        assertEquals(patched,source.read("长文"))
        copy.store.transaction { replace(source.store.snapshot().copy(libraryId = libraryId)) }
        assertEquals(patched,copy.read("长文"))
    }

    @Test fun existingMoveAndDeleteEntryPointsHonorRevisionAndRestoreTheOriginalCardId() {
        val repository = cards()
        val path = "原目录/掌握"
        assertTrue(repository.save(path,"旧版","用途"))
        val id = repository.idOf(path).value
        val first = repository.lifecycleRevision(id)
        assertTrue(repository.rename(id,"新目录/掌握",first))
        assertEquals(id,repository.idOf("新目录/掌握").value)
        org.junit.Assert.assertThrows(com.mindtravel.reduction.data.storage.library.CardLifecycleException::class.java) { repository.delete(id,first) }
        val current = repository.lifecycleRevision(id)
        assertTrue(repository.save("目的地/占用","占位"))
        assertFalse(repository.rename(id,"目的地/占用",current))
        assertTrue(repository.delete(id,current))
        val entry = org.json.JSONArray(repository.trashListJson()).getJSONObject(0)
        assertEquals(setOf("trashId","id","path","deletedAt"),entry.keySet())
        assertEquals(id,entry.getString("id"))
        assertEquals("新目录/掌握",entry.getString("path"))
        assertTrue(repository.restoreFromTrash(entry.getString("trashId")))
        assertFalse(repository.restoreFromTrash(entry.getString("trashId")))
        assertEquals(id,repository.idOf("新目录/掌握").value)
        assertEquals("旧版",repository.read(id))
    }

    @Test fun editorSavePreservesTheCardIdAndReportsANamedDestinationConflict() {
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
        val saved = write("save", "cardId" to id, "revision" to revision, "path" to "新目录/占用", "content" to "已保存的正文")
        assertEquals("saved-move-rejected", saved.getString("status"))
        assertEquals("原目录/笔记", repository.pathOf(id))
        assertEquals("另一张卡", repository.read("新目录/占用"))
        assertTrue(requireNotNull(repository.read(id)).contains("已保存的正文"))
        assertEquals("version_conflict", write("save", "cardId" to id, "revision" to revision, "path" to "新目录/移动", "content" to "陈旧编辑").getString("status"))
        assertNull(repository.read("新目录/移动"))
        assertEquals("saved", write("save", "cardId" to id, "revision" to saved.getString("revision"), "path" to "新目录/移动", "content" to "新正文").getString("status"))
        assertEquals(id, repository.idOf("新目录/移动").value)
        assertTrue(requireNotNull(repository.read(id)).contains("新正文"))
    }

    private fun cards() = testCards(Files.createTempDirectory("cards").toFile())

    private fun saveEditor(repository: CardRepository, reference: String, content: String): String {
        val request = org.json.JSONObject(repository.cardEditorSnapshot(repository.idOf(reference).value))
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
        val refused = runCatching { cards.patch("*** Update Card: 任务记录\n+加一行") }.exceptionOrNull()
        assertTrue(refused is CardPatch.Invalid && refused.message!!.contains("由程序写入"))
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
        cards.patch("*** Update Card: 备忘\n+- 交报告")
        val id = cards.idOf("备忘").value
        cards.delete("备忘")
        assertEquals(listOf(id,id,id), changed)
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
    fun movingACardKeepsItsTextAndPurpose() {
        val cards = cards()
        cards.save("需求·短期", "- 耳机手势", "近期要动手的")
        cards.save("备忘", "- 买电池", "零碎待办")
        val said = cards.patch("*** Move Card: 需求·短期 -> 产品需求/短期\n*** Update Card: 产品需求/短期\n+- 悬浮卡片")
        assertEquals(2, said.size)
        assertEquals(null, cards.read("需求·短期"))
        assertEquals(listOf("- 耳机手势", "- 悬浮卡片"), cards.read("产品需求/短期")!!.lines().filter { it.isNotBlank() })
        assertEquals("近期要动手的", cards.purpose("产品需求/短期"))

        val original = cards.idOf("产品需求/短期")
        val preserved = cards.read(original.value)
        val other = cards.idOf("备忘")
        assertFalse(cards.rename(other.value,"产品需求/短期"))
        assertEquals(original,cards.idOf("产品需求/短期"))
        assertEquals(other,cards.idOf("备忘"))
        assertEquals("- 买电池",cards.read(other.value))
        assertEquals(original.value,cards.resolveLink("需求·短期"))

        // Independent identities can still arrive at the same path through sync or import.
        cards.store.transaction { put(checkNotNull(card(other)).copy(folder="产品需求",title="短期")) }
        assertEquals(2,cards.list().count { it.name == "产品需求/短期" })
        assertEquals("- 买电池",cards.read(other.value))
        assertEquals(preserved,cards.read(original.value))
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { cards.read("产品需求/短期") }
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

        cards.patch("*** Update Card: 相册\n-![口述](media:$sound)")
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

}
