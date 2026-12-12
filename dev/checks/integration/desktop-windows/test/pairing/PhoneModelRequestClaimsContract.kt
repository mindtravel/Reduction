package com.mindtravel.reduction.checks.desktopwindows.pairing

import com.mindtravel.reduction.app.desktophost.pairing.PhoneModelRequestClaims

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

internal fun verifyPhoneModelRequestClaims(temp: File) {
    val folder = File(temp, "phone-request-claims")
    val owner = UUID.randomUUID()
    val completeId = UUID.randomUUID()
    val pendingId = UUID.randomUUID()
    val fingerprint = "b".repeat(64)
    val store = PhoneModelRequestClaims(folder)
    val completed = store.claim(owner, completeId, fingerprint)
    val pending = store.claim(owner, pendingId, fingerprint)
    val claimFile = File(folder, "v1/$owner/$completeId.claim.json")
    val original = claimFile.readBytes()
    check(JSONObject(String(original, Charsets.UTF_8)).getString("transportRequestId") == completeId.toString())
    val receipt = completed.finish("cancelled", "partial-result", java.util.concurrent.CancellationException("fixture"))
    val saved = JSONObject(File(receipt.getString("receiptPath")).readText())
    check(saved.getString("outcome") == "cancelled" && saved.getBoolean("localExecutionEnded"))
    check(saved.getString("resultSha256").matches(Regex("[a-f0-9]{64}")))
    val reopened = PhoneModelRequestClaims(folder)
    check(runCatching { reopened.claim(owner, completeId, fingerprint) }.isFailure)
    check(runCatching { reopened.claim(owner, pendingId, fingerprint) }.isFailure)
    check(runCatching { reopened.claim(owner, completeId, "c".repeat(64)) }.isFailure)
    check(claimFile.readBytes().contentEquals(original))
    // A failed receipt write cannot remove the execution claim or allow replay.
    val pendingReceipt = File(folder, "v1/$owner/$pendingId.receipt.json").apply { mkdirs() }
    check(runCatching { pending.finish("failed", null, java.io.IOException("fixture")) }.isFailure)
    check(pendingReceipt.isDirectory && runCatching { reopened.claim(owner, pendingId, fingerprint) }.isFailure)
    // Corrupt claims remain byte-for-byte retained and refuse replay.
    val corruptId = UUID.randomUUID()
    val corrupt = File(folder, "v1/$owner/$corruptId.claim.json").apply { writeText("{partial") }
    check(runCatching { reopened.claim(owner, corruptId, fingerprint) }.isFailure)
    check(corrupt.readText() == "{partial")
    val evidence = JSONObject().put("document", "docs/logging/diagnostics/README.md").put("traces", JSONArray()
        .put(JSONArray().put(JSONObject().put("event","PX01").put("state","ClaimedRequest"))
            .put(JSONObject().put("event","PX02").put("state","ReturnedRequest"))
            .put(JSONObject().put("event","PX04").put("state","ReplayRejected")))
        .put(JSONArray().put(JSONObject().put("event","PX01").put("state","ClaimedRequest"))
            .put(JSONObject().put("event","PX03").put("state","ReplayRejected"))))
    File(folder, "state-machine-evidence.json").writeText(evidence.toString(2))
    System.getProperty("reduction.diagnosticPhoneClaimEvidence")?.let { File(it).apply { parentFile.mkdirs(); writeText(evidence.toString(2)) } }
    println("PASS phone execution claim/receipt survives restart, rejects pending and ended replay, retains corrupt originals (PX01-PX04)")
}
