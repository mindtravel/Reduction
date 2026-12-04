package com.mindtravel.reduction.plugin.harness.legacy.host.workspace

import com.mindtravel.reduction.plugin.harness.legacy.host.cards.CardDeliveries
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.StaffDeliveries
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.json
import com.mindtravel.reduction.runtime.workspace.TaskOriginals
import com.mindtravel.reduction.runtime.workspace.WorkspaceSourcePages
import com.mindtravel.reduction.runtime.workspace.objects

import com.mindtravel.reduction.runtime.loading.tool.WorkspaceCardAuthorization

import com.mindtravel.reduction.plugin.harness.legacy.node.engine.ArtifactVerifier
import com.mindtravel.reduction.plugin.harness.shared.WorkspaceCardExchange
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.Base64
import java.util.concurrent.CancellationException

/** Only a planned literal path or the last card committed to this ticket/node/slot may supply an artifact. */
class WorkspaceArtifactAccess(root: File, private val policy: WorkspaceCardAuthorization, private val checkAuthority: () -> Unit) {
    private val workspace = WorkspaceSourcePages(root, policy::requireFile, ::requireAuthority)
    data class Assessment(val receipt: JSONObject? = null, val reason: String = "", val retryable: Boolean = true)

    private fun requireAuthority() {
        try { checkAuthority() }
        catch (e: CancellationException) { throw e }
        catch (_: IllegalStateException) { throw com.mindtravel.reduction.runtime.loading.tool.ToolProblem("permission","工作区授权已变化") }
        catch (_: IllegalArgumentException) { throw com.mindtravel.reduction.runtime.loading.tool.ToolProblem("permission","工作区绑定已变化") }
    }

    fun assess(ticket: JSONObject, folder: File, calls: JSONArray, node: String, item: JSONObject, rule: JSONObject): Assessment {
        val subject = item.getString("subject")
        val slot = item.getString("id")
        try {
            requireAuthority()
            val cards = ticket.optJSONObject("deliveredCards") ?: JSONObject()
            val rows = cards.keys().asSequence().map(cards::getJSONObject).toList()
            // Ordered host audit rows; an invalid newer submission cannot fall back to an older card or workspace file.
            val submitted = calls.objects().lastOrNull { call ->
                call.optString("tool") == "card" && call.optString("node") == node && call.optString("slot") == slot &&
                    (call.optJSONArray("receipts")?.objects()?.any { it.optString("kind") == "card" } == true ||
                        rows.any { it.optString("callId") == call.getString("callId") ||
                            it.optString("releaseCallId") == call.getString("callId") })
            }
            val result = if (submitted == null) {
                val savedSource = ticket.optJSONObject("deliveryProgress")?.optJSONArray("fulfilled")?.objects()
                    ?.singleOrNull { it.optString("node") == node && it.optString("id") == slot }
                    ?.optJSONObject("receipt")?.optString("source")
                val source = item.optString("source").ifBlank { ticket.optString("artifactSource") }
                    .ifBlank { savedSource?.takeIf { it in setOf("work","workspace") } ?: "workspace" }
                require(source in setOf("work", "workspace")) { "请选择产物来源 work 或 workspace" }
                val archived = reviewedFile(ticket,folder,node,slot,subject,source)
                if (archived != null) {
                    requireSource(source, subject)
                    checkBytes(archived,subject,rule,JSONObject().put("source",source),null,archived.name)
                } else {
                    val destination = folder.takeUnless { ticket.optString("status") == "done" }
                    try {
                        inspectResult(folder,subject,source) { file ->
                            checkBytes(file,subject,rule,JSONObject().put("source",source),destination)
                        }
                    } catch (missing: java.nio.file.NoSuchFileException) {
                        // Older tickets predate explicit output sources and used this fallback.
                        if (source != "workspace" || item.has("source") || ticket.has("artifactSource")) throw missing
                        inspectResult(folder,subject,"work") { file ->
                            checkBytes(file,subject,rule,JSONObject().put("source","work"),destination)
                        }
                    }
                }
            } else {
                if (submitted.optString("status") != "ok") return Assessment(reason = "最新成果卡操作尚未成功")
                val operation = submitted.optString("operationId").takeIf(String::isNotBlank)
                    ?: return Assessment(reason = "最新成果卡缺少可核验的操作回执")
                val matching = rows.filter {
                    it.optString("releaseCallId") == submitted.getString("callId") &&
                        it.optString("operationId") == operation &&
                        it.optString("node") == node && it.optString("slot") == slot && CardDeliveries.released(it)
                }
                if (matching.size > 1) return Assessment(reason = "最新操作把多张成果卡交到同一槽，无法唯一定位", retryable = false)
                val card = matching.singleOrNull() ?: return Assessment(reason = "最新成果卡交付已撤回或未获确认")
                cardArtifact(folder, subject, rule, card)
            }
            requireAuthority()
            return result
        } catch (e: CancellationException) {
            throw e
        } catch (e: com.mindtravel.reduction.runtime.loading.tool.ToolProblem) {
            return Assessment(reason = "无法在当前工作区授权下读取 $subject", retryable = e.code != "permission")
        } catch (_: java.nio.file.NoSuchFileException) {
            return Assessment(reason = "缺少产物 $subject")
        } catch (_: java.nio.file.AccessDeniedException) {
            return Assessment(reason = "无权读取产物 $subject", retryable = false)
        } catch (_: SecurityException) {
            return Assessment(reason = "无权读取产物 $subject", retryable = false)
        } catch (e: IllegalArgumentException) {
            return Assessment(reason = e.message ?: "产物格式无效")
        } catch (_: java.io.IOException) {
            return Assessment(reason = "产物无法完整读取：$subject")
        }
    }

    private fun requireSource(source: String, subject: String) {
        if (source == "work") policy.requireBinding()
        else policy.requireSnapshotFile(workspace.snapshotPath(subject, artifact = true).toFile())
    }

    private fun <T> inspectResult(folder: File, subject: String, source: String, inspect: (File) -> T): T {
        requireSource(source, subject)
        if (source == "workspace") return workspace.inspectArtifact(subject,inspect)
        val shell = TaskOriginals.workFolder(folder)
        val root = shell.toPath().toRealPath()
        require(root == folder.toPath().toRealPath().resolve(shell.name)) { "工单工作目录必须位于该工单内" }
        val work = WorkspaceSourcePages(root.toFile(), { file ->
            val actual = file.toPath().toRealPath()
            require(actual.startsWith(root)) { "产物超出该工单的工作目录" }
            actual.toFile()
        }, ::requireAuthority)
        return work.inspectArtifact(subject,inspect)
    }

    private fun reviewedFile(ticket: JSONObject, folder: File, node: String, slot: String, subject: String, source: String): File? {
        if (ticket.optString("status") != "done") return null
        val saved = ticket.optJSONObject("deliveryProgress")?.optJSONArray("fulfilled")?.objects()
            ?.singleOrNull { it.optString("node") == node && it.optString("id") == slot }?.optJSONObject("receipt")
        if (saved?.optString("source") != source || saved.optString("ref") != subject) return null
        return TaskOriginals.findOutput(folder,saved.getString("revision"))
            ?: throw java.nio.file.NoSuchFileException(subject)
    }

    private fun cardArtifact(folder: File, subject: String, rule: JSONObject, row: JSONObject): Assessment {
        val title = row.getString("title")
        policy.requireBinding()
        policy.requireDelivery(title)
        val frozen = WorkspaceCardExchange.packages(folder)
        val revision = row.optString("packageRevision").takeIf { it.matches(Regex("[0-9a-f]{64}")) }
            ?: return Assessment(reason = "最新成果卡缺少冻结版本：$subject")
        val card = try { frozen.card(revision) }
            catch (_: IllegalStateException) { return Assessment(reason = "最新成果卡的冻结版本缺失或损坏：$subject") }
        require(card.id.value == row.getString("id") && listOf(card.folder,card.title).filter(String::isNotEmpty).joinToString("/") == title &&
            StaffDeliveries.digest(card.document.toByteArray()) == row.getString("sha256")) { "成果卡版本与本次交付回执不符" }
        val originals = card.attachments.filter { it.filename == subject }.distinctBy { it.content }
        val links = Jsoup.parse(card.document).select("a[download][href]").asSequence().filter { it.attr("download") == subject }
            .map { it.attr("href") }.filter { it.startsWith("data:", ignoreCase = true) }.distinct().toList()
        if (originals.size + links.size == 0) return Assessment(reason = "最新成果卡缺少名为 $subject 的附件或内嵌下载文件")
        val ambiguous = Assessment(reason = "最新成果卡有多个内容不同的同名产物 $subject，无法唯一定位", retryable = false)
        if (originals.size > 1) return ambiguous
        var contentHash = originals.singleOrNull()?.content?.value
        var embedded: ByteArray? = null
        for (link in links) {
            val bytes = embeddedBytes(link,subject)
            val hash = StaffDeliveries.digest(bytes)
            if (contentHash != null && contentHash != hash) return ambiguous
            contentHash = hash
            if (originals.isEmpty() && embedded == null) embedded = bytes
        }
        val origin = JSONObject().put("source", "card").put("cardId", card.id.value).put("packageRevision", revision)
            .put("cardRevision",row.getString("sha256")).put("callId",row.getString("releaseCallId"))
        val result = if (originals.isNotEmpty()) {
            val ref = originals.single()
            frozen.inspectOriginal(revision, ref.id) { file ->
                checkBytes(file,subject,rule,origin.put("attachmentId",ref.id.value),folder,ref.content.value)
            }
        } else {
            val copy = Files.createTempFile("reduction-card-download-", ".tmp")
            try {
                Files.write(copy, checkNotNull(embedded))
                checkBytes(copy.toFile(),subject,rule,origin,folder)
            } finally { Files.deleteIfExists(copy) }
        }
        policy.requireBinding()
        policy.requireDelivery(title)
        return result
    }

    private fun embeddedBytes(link: String, subject: String): ByteArray {
        val split = link.indexOf(',')
        require(split > 4) { "内嵌下载文件格式无效：$subject" }
        val body = link.substring(split + 1)
        return if (link.substring(5,split).endsWith(";base64", true)) {
            try { Base64.getDecoder().decode(body.filterNot { it in " \t\r\n" }) }
            catch (_: IllegalArgumentException) { throw IllegalArgumentException("内嵌下载文件 Base64 无效：$subject") }
        } else percentBytes(body)
    }

    private fun percentBytes(value: String): ByteArray {
        val out = ByteArrayOutputStream()
        var offset = 0
        while (offset < value.length) {
            val mark = value.indexOf('%', offset).let { if (it == -1) value.length else it }
            out.write(value.substring(offset,mark).toByteArray(Charsets.UTF_8))
            if (mark == value.length) break
            val hex = value.substring(mark + 1, minOf(mark + 3,value.length))
            require(hex.length == 2 && hex.all { it.digitToIntOrNull(16) != null }) { "内嵌下载文件编码无效" }
            out.write(hex.toInt(16))
            offset = mark + 3
        }
        return out.toByteArray()
    }

    private fun checkBytes(file: File, subject: String, rule: JSONObject, origin: JSONObject, folder: File?, expected: String? = null): Assessment {
        val checked = ArtifactVerifier.verify(file, subject, rule)
        if (expected != null && expected != checked.revision) return Assessment(reason = "成果卡附件内容与冻结摘要不符：$subject")
        if (checked.missing.isNotEmpty()) return Assessment(reason = checked.missing.joinToString("；"))
        if (folder != null) TaskOriginals.archiveOutput(folder,file,checked.revision,checked.size)
        return Assessment(receipt = origin.put("kind",rule.getString("kind")).put("ref",subject)
            .put("revision",checked.revision).put("size",checked.size).apply {
                if (checked.memberRevisions.isNotEmpty()) put("memberRevisions",JSONObject(checked.memberRevisions))
            })
    }
}
