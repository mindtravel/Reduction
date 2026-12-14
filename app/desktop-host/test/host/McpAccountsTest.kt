package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class McpAccountsTest {
    private fun report(state: String, initial: String? = null, loginStarted: Boolean = false) = JSONObject().apply {
        put("identity", when (state) {
            "ready", "completed" -> "ready"; "required" -> "required"; "cancelled" -> "cancelled"
            "changed" -> "changed"; else -> "unknown"
        })
        put("health", when (state) { "offline", "failed" -> "offline"; "ready", "completed", "required" -> "ready"; else -> "unknown" })
        put("state", state)
        if (initial != null) put("initial", initial).put("loginStarted", loginStarted)
    }

    @Test fun observedTransitions() {
        fun scenario(expected: String, check: String = "required", login: String = "completed",
                     verify: String = "ready", foreground: Boolean = true, join: Boolean = false) {
            val trace = java.util.Collections.synchronizedList(mutableListOf<String>())
            var attempts = 0
            val entered = CountDownLatch(1)
            val release = CountDownLatch(if (join) 1 else 0)
            val accounts = McpAccounts({ _, action, _ ->
                when (action) {
                    "check" -> report(check)
                    "login" -> {
                        if (check != "required") report(check, check, false)
                        else {
                            attempts++
                            entered.countDown()
                            kotlin.check(release.await(3, TimeUnit.SECONDS))
                            when (login) {
                                "completed" -> report(verify, "required", true)
                                else -> report(login, "required", true)
                            }
                        }
                    }
                    else -> report(login, login, true)
                }
            }) { edge, state -> trace.add(edge + "=" + state) }
            if (foreground) accounts.foreground()
            fun invoke() = try {
                accounts.ensure("xhs", true, CancelSignal())
                "ready"
            } catch (e: ToolProblem) { e.code }
            if (join) {
                val pending = CompletableFuture.supplyAsync { invoke() }
                assertTrue(entered.await(3, TimeUnit.SECONDS))
                val another = CompletableFuture.supplyAsync { invoke() }
                try {
                    for (i in 1..100) {
                        if (trace.contains("AU04=Pending")) break
                        Thread.sleep(10)
                    }
                } finally { release.countDown() }
                assertEquals(expected, pending.get(4, TimeUnit.SECONDS))
                assertEquals(expected, another.get(4, TimeUnit.SECONDS))
                assertEquals(1, attempts)
            } else assertEquals(expected, invoke())
            if (!foreground || check == "offline") assertEquals(0, attempts)
            println("AUTH_TRACE " + trace.joinToString(" "))
        }
        scenario("ready", check = "ready")
        scenario("unavailable", check = "offline")
        scenario("login_required", foreground = false)
        scenario("unavailable", login = "failed")
        scenario("login_cancelled", login = "cancelled")
        scenario("ready", join = true)
        scenario("permission", verify = "changed")
        scenario("unavailable", verify = "offline")
        scenario("login_required", verify = "required")
    }

    @Test fun cancelledAndRevokedLoginCannotRestoreAccess() {
        for (revoke in listOf(true, false)) {
            val entered = CountDownLatch(1)
            val exited = CountDownLatch(1)
            val accounts = McpAccounts({ _, action, child ->
                if (action == "check") report("required") else {
                    entered.countDown()
                    for (i in 1..300) { if (child.isCancelled) break; Thread.sleep(10) }
                    if (child.isCancelled) exited.countDown()
                    report("completed", "required", true)
                }
            })
            accounts.foreground()
            val signal = CancelSignal()
            val pending = CompletableFuture.supplyAsync {
                runCatching { accounts.ensure("xhs", true, signal) }.isFailure
            }
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            if (revoke) accounts.invalidate("xhs") else signal.cancel()
            assertTrue(pending.get(4, TimeUnit.SECONDS))
            assertTrue(exited.await(4, TimeUnit.SECONDS))
            assertFalse(accounts.status("xhs").getBoolean("busy"))
            assertNotEquals("ready", accounts.status("xhs").getString("identity"))
        }
    }
}
