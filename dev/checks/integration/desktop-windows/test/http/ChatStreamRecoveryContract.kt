package com.mindtravel.reduction.checks.desktopwindows.http

import com.mindtravel.reduction.app.desktophost.http.PageLink

import com.mindtravel.reduction.runtime.api.events.EventSink
import com.mindtravel.reduction.runtime.api.events.NativeEvent
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** Uses the production PageLink, with isolated history and streams, never a running user host. */
object ChatStreamRecoveryContract {
    private fun row(id: String, role: String, content: String) = JSONObject()
        .put("id", id).put("at", 1).put("role", role).put("content", content)
    private fun take(subscription: PageLink.Subscription): JSONObject {
        val bytes = checkNotNull(subscription.poll(1000)) { "Missing queued SSE packet" }
        check(bytes.isNotEmpty()) { "Subscription closed before the expected packet" }
        return JSONObject(bytes.toString(Charsets.UTF_8).removePrefix("data: ").trimEnd())
    }
    private fun snapshot(link: PageLink) = link.subscribe().let { try { take(it) } finally { it.close() } }

    @JvmStatic fun main(args: Array<String>) {
        offlineTurnsAndHistoryWindow()
        originalWireAndEpoch()
        atomicSubscriptionOrdering()
        slowAndDisconnectedConsumers()
        failedHistoryLeavesTaskStateAlone()
        audioAndApprovalsAreNotReplayed()
        println(JSONObject().put("chatStreamRecovery", "passed").put("checks", JSONArray(listOf(
            "offline-A-to-B", "offline-terminal", "initial-active", "persist-before-done",
            "same-name-tools", "wire-and-epoch", "atomic-order", "slow-and-disconnected",
            "history-read-failure", "no-audio-or-approval-replay"))))
    }

    private fun offlineTurnsAndHistoryWindow() {
        val history = AtomicReference(JSONArray().put(row("uA", "user", "Question A")).toString())
        val page = PageLink({ history.get() })
        check(snapshot(page).isNull("active"))
        page.onReplyBegin("A", "Question A", "uA")
        page.onChatToken("A", "unfinished A")
        check(snapshot(page).getJSONObject("active").getString("id") == "A")
        history.set(JSONArray().put(row("uA", "user", "Question A"))
            .put(row("aA", "assistant", "done A")).put(row("uB", "user", "Question B")).toString())
        page.onChatDone("A", "done A")
        page.onReplyBegin("B", "Question B", "uB")
        page.onChatToken("B", "preamble")
        page.onToolStarted("B", "lookup", "first", "{\"q\":1}")
        page.onToolStarted("B", "lookup", "second", "{\"q\":2}")
        page.onToolFinished("B", "lookup", 8, true, "  first receipt\n")
        val tools = snapshot(page).getJSONObject("active")
        check(tools.getString("content") == "" && tools.getString("phase") == "tools")
        check(tools.getJSONArray("tools").getJSONObject(0).getString("state") == "done")
        check(tools.getJSONArray("tools").getJSONObject(1).getString("state") == "running")
        check(tools.getJSONArray("tools").getJSONObject(0).getString("result") == "  first receipt\n")
        page.onToolFinished("B", "lookup", 9, false, "second failed")
        val content = "    code\n\n## title\n"
        content.forEach { page.onChatToken("B", it.toString()) }
        page.onTtsStart("B")
        page.onChatDone("A", "late A")
        val active = snapshot(page)
        check(active.getBoolean("speaking"))
        check(active.getJSONObject("active").getString("id") == "B")
        check(active.getJSONObject("active").getString("originMessageId") == "uB")
        check(active.getJSONObject("active").getString("content") == content)
        check(active.getJSONArray("history").length() == 3)
        history.set(JSONArray(history.get()).put(row("aB", "assistant", content)).toString())
        page.onHistoryChanged()
        check(snapshot(page).getJSONArray("history").length() == 3) { "CR10 published final appeared beside active reply" }
        page.onChatDone("B", content); page.onTtsDone("B")
        val complete = snapshot(page)
        check(complete.isNull("active") && !complete.getBoolean("speaking"))
        check(complete.getJSONArray("history").getJSONObject(3).getString("content") == content)
        for (abort in listOf(false, true)) {
            page.onAgentReplyBegin("retry", "uB")
            page.onChatToken("retry", "partial")
            if (abort) page.onChatAborted("retry") else page.onChatError("retry", "failed")
            check(snapshot(page).isNull("active"))
        }
    }

    private fun originalWireAndEpoch() {
        check(NativeEvent.ReplyBegin::class.java.getConstructor(String::class.java, String::class.java) != null)
        check(NativeEvent.AgentReplyBegin::class.java.getConstructor(String::class.java) != null)
        val events = mutableListOf<NativeEvent>()
        val sink = object : EventSink { override fun emit(event: NativeEvent) { events += event } }
        sink.onReplyBegin("id", " raw\n"); sink.onReplyBegin("id", " raw\n", "origin")
        sink.onAgentReplyBegin("id"); sink.onAgentReplyBegin("id", "origin")
        check(events.take(2).all { it.wire == "onReplyBegin" && it.arguments.toList() == listOf("id", " raw\n") })
        check(events.drop(2).all { it.wire == "onAgentReplyBegin" && it.arguments.toList() == listOf("id") })
        val first = PageLink(); val second = PageLink()
        check(snapshot(first).getString("epoch") != snapshot(second).getString("epoch"))
        val queued = PageLink({ JSONArray().put(row("queued-user", "user", "same text")).toString() })
        val subscriber = queued.subscribe()
        check(take(subscriber).getJSONArray("history").getJSONObject(0).getString("id") == "queued-user")
        queued.onReplyBegin("new-run", "same text", "queued-user")
        val begin = take(subscriber)
        check(begin.getString("originMessageId") == "queued-user" && begin.getJSONArray("args").length() == 2)
        subscriber.close()
    }

    private fun atomicSubscriptionOrdering() {
        val pool = Executors.newCachedThreadPool()
        try {
            val entered = CountDownLatch(1); val release = CountDownLatch(1); val reads = AtomicInteger()
            val rows = AtomicReference("[]")
            val page = PageLink({
                val captured = rows.get()
                if (reads.incrementAndGet() == 1) { entered.countDown(); check(release.await(3, TimeUnit.SECONDS)) }
                captured
            }, 2048)
            val connection = pool.submit<PageLink.Subscription> { page.subscribe() }
            check(entered.await(3, TimeUnit.SECONDS))
            rows.set(JSONArray().put(row("u", "user", "question")).toString())
            // This must finish while the history reader is blocked outside the PageLink lock.
            pool.submit { page.onReplyBegin("r", "question", "u"); page.onChatToken("r", " ") }.get(1, TimeUnit.SECONDS)
            release.countDown()
            val subscription = connection.get(3, TimeUnit.SECONDS)
            val initial = take(subscription)
            check(reads.get() == 2 && initial.getLong("sequence") == 2L)
            check(initial.getJSONObject("active").getString("content") == " ")
            page.onChatToken("r", "next")
            val next = take(subscription)
            check(next.getLong("sequence") == 3L && next.getString("epoch") == initial.getString("epoch"))
            subscription.close()

            val producer = pool.submit { repeat(500) { page.onChatToken("r", "x") } }
            val concurrent = page.subscribe()
            val snap = take(concurrent)
            var sequence = snap.getLong("sequence")
            val reconstructed = StringBuilder(snap.getJSONObject("active").getString("content"))
            producer.get(3, TimeUnit.SECONDS)
            while (reconstructed.length < 505) {
                val packet = take(concurrent)
                check(packet.getLong("sequence") == ++sequence)
                reconstructed.append(packet.getJSONArray("args").getString(1))
            }
            check(reconstructed.toString() == " next" + "x".repeat(500))
            concurrent.close()
        } finally { pool.shutdownNow() }
    }

    private fun slowAndDisconnectedConsumers() {
        val page = PageLink({ "[]" }, 4)
        val slow = page.subscribe(); val fast = page.subscribe(); take(fast)
        repeat(20) { page.onStatus("other", it.toString()); check(take(fast).getString("fn") == "onStatus") }
        check(slow.closed && !fast.closed); fast.close()
        val pool = Executors.newCachedThreadPool()
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        try {
            val blocked = page.subscribe { release.countDown() }
            val writer = pool.submit { page.writeTo(blocked, object : OutputStream() {
                override fun write(value: Int) = Unit
                override fun write(value: ByteArray) { entered.countDown(); release.await(3, TimeUnit.SECONDS) }
            }) }
            check(entered.await(3, TimeUnit.SECONDS))
            pool.submit { repeat(20) { page.onStatus("r", "progress") } }.get(1, TimeUnit.SECONDS)
            check(blocked.closed); release.countDown(); writer.get(3, TimeUnit.SECONDS)
            val broken = page.subscribe()
            check(runCatching { page.writeTo(broken, object : OutputStream() {
                override fun write(value: Int) { throw IOException("connection gone") }
            }) }.isFailure)
            check(broken.closed)
            page.onStatus("r", "still producing")
        } finally { release.countDown(); pool.shutdownNow() }
    }

    private fun failedHistoryLeavesTaskStateAlone() {
        val failing = AtomicBoolean(true)
        val page = PageLink({
            if (failing.get()) throw IOException("fixture history unavailable")
            JSONArray().put(row("u", "user", "question")).toString()
        })
        page.onReplyBegin("r", "question", "u")
        check(runCatching { page.subscribe() }.isFailure)
        check(!page.hasSubscribers())
        page.onChatToken("r", "still running\n")
        failing.set(false)
        check(snapshot(page).getJSONObject("active").getString("content") == "still running\n")
    }

    private fun audioAndApprovalsAreNotReplayed() {
        val page = PageLink()
        page.audio(1, byteArrayOf(1, 2)); page.audioEnd(1); page.askApproval("approval", "title", "message")
        val subscriber = page.subscribe()
        val initial = take(subscriber)
        check(initial.getString("signal") == "chatSnapshot" && initial.getLong("sequence") == 0L)
        check(subscriber.poll(10) == null)
        page.audio(2, byteArrayOf(3, 4)); check(!take(subscriber).has("sequence"))
        page.onStatus("r", "now"); check(take(subscriber).getLong("sequence") == 1L)
        val reconnected = page.subscribe(); check(take(reconnected).getLong("sequence") == 1L)
        check(reconnected.poll(10) == null)
        subscriber.close(); reconnected.close()
    }
}
