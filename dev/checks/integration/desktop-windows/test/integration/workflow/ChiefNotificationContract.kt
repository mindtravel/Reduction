package com.mindtravel.reduction.checks.desktopwindows.integration.workflow

import com.mindtravel.reduction.runtime.workspace.TaskOriginals



import com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefNotificationTarget
import com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefTickets
import com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefReports

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal fun verifyChiefNotifications(temp: File) {
    val directory = File(temp, "chief-notification-fixture")
    val store = com.mindtravel.reduction.app.desktophost.host.ChiefTickets(directory)
    val desktop = ChiefNotificationTarget("desktop", "desktop-turn", "desktop-message", 1)
    val desktopAgain = desktop.copy(turn = "desktop-follow-up", originMessageId = "desktop-another-message", originAt = 3)
    val mobile = ChiefNotificationTarget("phone/mobile", "mobile-turn", "mobile-message", 2)
    val other = mobile.copy(source = "phone/replacement")
    val root = "/fixture"
    fun bindings(path: String = root) = JSONArray().put(JSONObject().put("project", "fixture").put("root", path))
    fun ticket(goal: String) = JSONObject().put("project", "fixture").put("root", root)
        .put("goal", goal).put("sources", JSONArray())
    fun submit(goal: String, target: ChiefNotificationTarget? = null) =
        store.submit("request/$goal", "intent/$goal", ticket(goal), target)
    fun done(id: String, result: String) {
        store.update(id) { it.put("status", "done").put("phase", "已交付").put("result", result) }
    }

    val old = submit("old")
    check(store.claim("fixture")?.getString("id") == old)
    done(old, "旧结果")
    check(store.pendingNotifications(desktop.source, bindings()).isEmpty)
    val id = submit("monitor", desktop)
    check(submit("monitor", desktop) == id && store.notificationBound(id, desktop))
    check(store.submit("alias", "intent/monitor", ticket("monitor"), mobile) == id)
    check(store.submit("desktop-alias", "intent/monitor", ticket("monitor"), desktopAgain) == id)
    check(store.notificationBound(id, mobile) && store.notificationBound(id, desktopAgain))
    check(store.pendingNotifications("desktop", bindings()).isEmpty)
    check(store.claim("fixture")?.getString("id") == id)

    var committed = false
    store.onNotificationReady = {
        committed = store.pendingNotifications("desktop", bindings()).length() == 2 &&
            store.pendingNotifications(mobile.source, bindings()).length() == 1
    }
    store.update(id) { it.put("status", "queued").put("phase", "连接中断，准备重试") }
    check(!committed && store.pendingNotifications("desktop", bindings()).isEmpty)
    check(store.claim("fixture")?.getString("id") == id)
    done(id, "首次交付")
    check(committed)
    store.onNotificationReady = null

    val reopened = com.mindtravel.reduction.app.desktophost.host.ChiefTickets(directory)
    val notices = reopened.pendingNotifications("desktop", bindings())
    val desktopNotices = (0 until notices.length()).map(notices::getJSONObject).associateBy { it.getString("originMessageId") }
    val first = desktopNotices.getValue(desktop.originMessageId)
    val second = desktopNotices.getValue(desktopAgain.originMessageId)
    val phone = reopened.pendingNotifications(mobile.source, bindings()).getJSONObject(0)
    val notice = first.getString("id")
    check(first.getString("turn") == desktop.turn && first.getString("originMessageId") == desktop.originMessageId)
    check(first.getString("targetSource")==desktop.source && first.getString("recipientSource")==desktop.source)
    check(first.getString("subscriptionId").isNotBlank())
    check(first.getLong("originAt") == desktop.originAt && first.getString("kind") == "delivery")
    check(first.getString("ticket") == id && first.getString("summary") == "首次交付")
    check(first.getString("reportHref") == ChiefReports.href("fixture",id,first.getString("revision")))
    check(reopened.reportText("fixture", root, id, first.getString("revision")).contains("首次交付"))
    check(second.getString("ticket") == id && phone.getString("ticket") == id)
    check(phone.getString("turn") == mobile.turn && phone.getString("originMessageId") == mobile.originMessageId)
    check(listOf(first, second, phone).map { it.getString("revision") }.distinct().size == 1)
    check(listOf(first, second, phone).map { it.getString("id") }.distinct().size == 3)
    check(reopened.pendingNotifications(desktop.source, bindings("/rebound")).isEmpty)
    check(!reopened.acknowledgeNotification(mobile.source, notice, bindings()))
    check(!reopened.acknowledgeNotification(desktop.source, notice, bindings("/rebound")))
    check(reopened.acknowledgeNotification(desktop.source, notice, bindings()))
    check(reopened.acknowledgeNotification(desktop.source, notice, bindings()))
    check(reopened.pendingNotifications(desktop.source, bindings()).getJSONObject(0).getString("id") == second.getString("id"))
    check(reopened.acknowledgeNotification(desktop.source, second.getString("id"), bindings()))
    check(reopened.pendingNotifications(desktop.source, bindings()).isEmpty)
    check(reopened.pendingNotifications(mobile.source, bindings()).getJSONObject(0).getString("id") == phone.getString("id"))
    val mirrored = reopened.pendingNotifications(desktop.source, bindings(), mobile.source).getJSONObject(0)
    check(mirrored.getBoolean("mirrored") && mirrored.getString("id") == phone.getString("id"))
    check(mirrored.getString("targetSource")==mobile.source && mirrored.getString("recipientSource")==desktop.source)
    check(reopened.pendingNotifications(desktop.source, bindings("/rebound"), mobile.source).isEmpty)
    check(reopened.acknowledgeNotification(desktop.source, mirrored.getString("id"), bindings(), mobile.source))
    check(reopened.pendingNotifications(desktop.source, bindings(), mobile.source).isEmpty)
    check(reopened.pendingNotifications(mobile.source, bindings()).length() == 1)
    check(reopened.acknowledgeNotification(mobile.source, phone.getString("id"), bindings()))

    val legacyActive = submit("existing active")
    check(store.claim("fixture")?.getString("id") == legacyActive)
    check(store.submit("subscribe-active", "intent/existing active", ticket("existing active"), mobile) == legacyActive)
    done(legacyActive, "既有活动单交付")
    val activeDelivery = reopened.pendingNotifications(mobile.source, bindings()).getJSONObject(0)
    check(activeDelivery.getString("ticket") == legacyActive)
    check(reopened.acknowledgeNotification(mobile.source, activeDelivery.getString("id"), bindings()))

    val completed = store.submit("fixed-input", "fixed-intent", ticket("fully verified").put("inputRevision", "fixed"))
    check(store.claim("fixture")?.getString("id") == completed)
    done(completed, "旧单已经交付")
    check(reopened.pendingNotifications(desktop.source, bindings()).isEmpty)
    val completeRequest = ticket("fully verified").put("inputRevision", "fixed")
    var immediate = false
    store.onNotificationReady = { immediate = reopened.pendingNotifications(desktop.source, bindings()).length() == 1 }
    check(store.submit("use-fixed-input", "fixed-intent", completeRequest, desktopAgain) == completed)
    check(store.claim("fixture") == null && immediate)
    store.onNotificationReady = null
    val fromArchive = reopened.pendingNotifications(desktop.source, bindings()).getJSONObject(0)
    check(fromArchive.getString("ticket") == completed && fromArchive.getString("summary") == "旧单已经交付")
    check(reopened.acknowledgeNotification(desktop.source, fromArchive.getString("id"), bindings()))
    check(store.existing("use-fixed-input", "fixed-intent", desktopAgain) == completed)
    check(reopened.pendingNotifications(desktop.source, bindings()).isEmpty)

    val waiting = submit("needs answer", mobile)
    check(store.claim("fixture")?.getString("id") == waiting)
    store.update(waiting) {
        it.put("status", "paused").put("phase", "等待用户答复").put("userQuestion", "可以提供样本吗？").put("questionSource", "chief")
    }
    val question = reopened.pendingNotifications(mobile.source, bindings()).getJSONObject(0)
    check(question.getString("kind") == "input" && question.getString("question") == "可以提供样本吗？")
    check(reopened.pendingNotifications(other.source, bindings()).isEmpty)
    store.update(waiting) { it.put("status", "queued").remove("userQuestion") }
    check(reopened.pendingNotifications(mobile.source, bindings()).isEmpty)
    check(store.claim("fixture")?.getString("id") == waiting)
    done(waiting, "收到样本")
    val delivered = reopened.pendingNotifications(mobile.source, bindings()).getJSONObject(0)
    check(delivered.getString("id") != question.getString("id") && delivered.getString("kind") == "delivery")
    check(reopened.acknowledgeNotification(mobile.source, delivered.getString("id"), bindings()))

    repeat(10) { i ->
        val queued = submit("bounded/$i", desktop)
        check(store.claim("fixture")?.getString("id") == queued)
        done(queued, "任务已交付")
    }
    val page = reopened.pendingNotifications(desktop.source, bindings())
    check(page.length() == 8)
    for (i in 0 until page.length()) {
        check(reopened.acknowledgeNotification(desktop.source, page.getJSONObject(i).getString("id"), bindings()))
    }
    check(reopened.pendingNotifications(desktop.source, bindings()).length() == 2)

    val artifactTicket = submit("versioned output")
    check(store.claim("fixture")?.getString("id") == artifactTicket)
    val firstSha = "a".repeat(64)
    fun completeArtifact(sha: String) = store.update(artifactTicket) {
        it.put("status","done").put("phase","已交付").put("result","已列全位置 " + sha)
            .put("deliveryProgress",JSONObject().put("missing",JSONArray()).put("fulfilled",JSONArray().put(JSONObject()
                .put("node","n1").put("id","file1").put("kind","file").put("subject","清单.md").put("receipt",JSONObject()
                    .put("kind","file").put("source","work").put("ref","清单.md").put("revision",sha).put("size",10)))))
    }
    completeArtifact(firstSha)
    val firstRef = checkNotNull(reopened.reportOriginal("fixture",root,artifactTicket,"output-n1-file1",firstSha))
    check(firstRef.path == "清单.md" && firstRef.source == "work")
    val firstReport = reopened.report("fixture",root,JSONObject().put("ticket",artifactTicket).put("reportPage",0),trackReading=false)
    val originalHref = TaskOriginals.href("fixture",artifactTicket,firstRef.id,firstSha)
    check(firstReport.getString("markdown").contains(originalHref))
    completeArtifact("b".repeat(64))
    check(reopened.reportOriginal("fixture",root,artifactTicket,firstRef.id,firstSha) == firstRef)
    check(reopened.reportOriginal("fixture","/rebound",artifactTicket,firstRef.id,firstSha) == null)
    check(reopened.reportText("fixture",root,artifactTicket,firstReport.getString("revision")).contains(originalHref))
    check(runCatching { reopened.report("fixture",root,JSONObject().put("ticket",artifactTicket)
        .put("revision",firstReport.getString("revision")).put("reportPage",0).put("received",true)) }.isFailure)
    println("PASS Chief notification subscriptions, shared execution, completed reuse, retry suppression, scope, restart and independent acknowledgement")
}
