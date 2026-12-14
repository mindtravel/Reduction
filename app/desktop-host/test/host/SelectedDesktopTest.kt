package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.app.desktophost.host.SelectedDesktop.*
import org.junit.Assert.*
import org.junit.Test

class SelectedDesktopTest {
    private val target = Identity(App.CODEX, 12, 123, 42, "user", "project", "thread", "editor")
    private var seen = Observation(target, empty = true, idle = true)
    private val operation = "ticket-123"
    private var writes = 0
    private var adapterCalls = 0
    private var duringCommit: () -> Unit = {}
    private var response: () -> Receipt? = { Receipt(target, operation, "run") }
    private val port = object : Port {
        override fun observe() = seen
        override fun submitIfUnchanged(expected: Observation, request: String, instruction: String): Delivery {
            adapterCalls++
            duringCommit()
            if (seen != expected) return Delivery.Refused
            assertEquals("fixture",instruction)
            assertEquals(operation,request)
            writes++
            return Delivery.Sent(response())
        }
    }

    private fun selected() = requireNotNull(SelectedDesktop.select(listOf(target),operation))
    private fun deliver(selection: SelectedDesktop = selected()) = selection.send(port,"fixture")

    @Test fun DS02_Stopped() {
        for (choices in listOf(emptyList(),listOf(target,target),listOf(target.copy(thread="")),
            listOf(target.copy(window=0)),listOf(target.copy(processStart=0)),listOf(target.copy(project=" ")))) {
            assertNull(SelectedDesktop.select(choices,operation))
        }
        assertNull(SelectedDesktop.select(listOf(target),""))
        assertEquals(0,adapterCalls)
    }

    @Test fun DS01_Selected_DS03_Stopped() {
        for (changed in listOf(target.copy(app=App.ANTIGRAVITY),target.copy(pid=13),target.copy(processStart=124),
            target.copy(window=43),target.copy(account="other"),target.copy(project="other"),
            target.copy(thread="other"),target.copy(editor="other"))) {
            seen = seen.copy(identity=changed)
            assertEquals(Outcome.STOPPED,deliver())
        }
        assertEquals(0,adapterCalls)
        seen = seen.copy(identity=target)
        duringCommit = { seen = seen.copy(identity=target.copy(thread="switched")) }
        assertEquals(Outcome.STOPPED,deliver())
        assertEquals(1,adapterCalls)
        assertEquals(0,writes)
    }

    @Test fun DS01_Selected_DS04_Stopped() {
        for (unsafe in listOf(seen.copy(empty=false),seen.copy(empty=null),seen.copy(idle=false),seen.copy(idle=null))) {
            seen=unsafe
            assertEquals(Outcome.STOPPED,deliver())
        }
        assertEquals(0,adapterCalls)
        seen=Observation(target,true,true)
        duringCommit = { seen=seen.copy(empty=false) }
        assertEquals(Outcome.STOPPED,deliver())
        assertEquals(0,writes)
    }

    @Test fun DS01_Selected_DS05_Stopped() {
        assertEquals(Outcome.STOPPED,selected().send(null,"fixture"))
        assertEquals(Outcome.STOPPED,selected().send(object : Port by port {
            override fun observe(): Observation? = null
        },"fixture"))
        assertEquals(0,adapterCalls)
    }

    @Test fun DS01_Selected_DS06_Received_DS08_Stopped() {
        for (app in App.values()) {
            val chosen=target.copy(app=app)
            seen=seen.copy(identity=chosen)
            response={Receipt(chosen,operation,"run")}
            val selection=requireNotNull(SelectedDesktop.select(listOf(chosen),operation))
            assertEquals(Outcome.RECEIVED,deliver(selection))
            assertEquals(Outcome.STOPPED,deliver(selection))
        }
        assertEquals(2,writes)
    }

    @Test fun DS01_Selected_DS07_Unknown() {
        for (receipt in listOf(null,Receipt(target,"other","run"),Receipt(target.copy(thread="other"),operation,"run"),
            Receipt(target,operation,""))) {
            response={receipt}
            val selection=selected()
            assertEquals(Outcome.UNKNOWN,deliver(selection))
            assertEquals(Outcome.STOPPED,deliver(selection))
        }
        response={throw java.io.IOException()}
        assertEquals(Outcome.UNKNOWN,deliver())
        assertEquals(5,writes)
    }
}
