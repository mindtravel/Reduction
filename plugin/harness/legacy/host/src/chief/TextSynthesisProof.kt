package com.mindtravel.reduction.plugin.harness.legacy.host.chief

import com.mindtravel.reduction.plugin.harness.legacy.host.staff.StaffDeliveries
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.json
import com.mindtravel.reduction.runtime.workspace.objects


import com.mindtravel.reduction.runtime.api.storage.LedgerSql
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/** Extra proof for a parent which actually executed nodes before the final summary disconnected. */
internal object TextSynthesisProof {
    private val sha256 = Regex("[0-9a-f]{64}")

    fun matches(sql: LedgerSql, directory: File, ticket: JSONObject, folder: File): Boolean {
        val id = ticket.getString("id")
        val report = sql.rows("SELECT revision,markdown,status FROM chief_report WHERE ticket=? AND project=? AND root=? ORDER BY seq DESC LIMIT 1",
            id,ticket.getString("project"),ticket.getString("root")).singleOrNull() ?: return false
        if (report[2] != ticket.getString("status") || StaffDeliveries.digest(report[1].toByteArray()) != report[0]) return false
        val archive = folder.toPath().toAbsolutePath().normalize()
        val owner = directory.toPath().toRealPath()
        if (!archive.startsWith(owner.resolve("work")) || archive.toRealPath() != archive) return false
        val nodes = ticket.getJSONArray("nodes").objects()
        for ((index,node) in nodes.withIndex()) {
            val slots = node.getJSONArray("deliverables").objects()
            if (slots.size != 1 || slots.single().optString("kind") != "text" || node.optString("stopReason") != "returned") return false
            val value = node.optString("textDelivery")
            if (value.isBlank() || value != node.optString("output") || !report[1].contains(value)) return false
            val expected = "node-" + (index + 1) + "/result.md"
            if (node.optString("artifact") != expected) return false
            val file = archive.resolve(expected)
            if (!Files.isRegularFile(file, NOFOLLOW_LINKS) || file.toRealPath() != file) return false
            val bytes = value.toByteArray()
            if (!Files.newInputStream(file, NOFOLLOW_LINKS).use { it.readNBytes(bytes.size+1).contentEquals(bytes) }) return false
        }
        return sql.rows("SELECT node,name,status,error,receipts,reserved,ended FROM workspace_call WHERE ticket=?",id).all { row ->
            val receipts = JSONArray(row[4]).objects()
            nodes.any { it.getString("id")==row[0] } && row[1] in setOf("read", "read_workspace") && row[5]=="0" && !row[6].isNullOrBlank() &&
                when (row[2]) {
                    "ok" -> receipts.all { sourceReceipt(it,ticket) }
                    "failed" -> row[3] in setOf("invalid_arguments","not_found","version_conflict") && receipts.isEmpty()
                    else -> false
                }
        }
    }

    private fun sourceReceipt(receipt: JSONObject, ticket: JSONObject): Boolean {
        val ref = receipt.optString("ref")
        val revision = receipt.optString("revision")
        if (receipt.optString("kind") != "source" || !sha256.matches(revision)) return false
        return when {
            ref.startsWith("workspace/source/version/") -> ref.removePrefix("workspace/source/version/").substringBefore('/') == revision
            ref.startsWith("workspace/report/") -> ref.substringAfterLast('/') == revision
            ref.startsWith("file/") -> {
                val index = ref.removePrefix("file/").toIntOrNull() ?: return false
                val file = ticket.optJSONArray("sources")?.optJSONObject(index) ?: return false
                file.optString("textSha256", file.optString("sha256")) == revision &&
                    StaffDeliveries.digest(file.getString("text").toByteArray()) == revision
            }
            else -> false
        }
    }
}
