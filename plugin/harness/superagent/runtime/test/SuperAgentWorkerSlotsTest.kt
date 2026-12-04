package com.mindtravel.reduction.plugin.harness.superagent.runtime

import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.StartKind
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.WorkerSlots
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Later
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger

class SuperAgentWorkerSlotsTest {
    @Test fun startsAndRunningWorkersHoldOneSlotPerTicket() {
        val running=mutableListOf("t1");val slots=WorkerSlots({running.toList()},{3})
        slots.reserve("t2",StartKind.launch);slots.reserve("t3",StartKind.wake)
        assertEquals(3,slots.used());assertEquals(1,slots.launches())
        try {slots.reserve("t4",StartKind.wake);fail("No slot")}catch(_:Later){}
        slots.reserve("t3",StartKind.wake);slots.free("t3");slots.reserve("t4",StartKind.launch)
        running.add("t2");assertEquals(3,slots.used())
    }
    @Test fun aHumanFollowupHasExactlyOneExtraSlot() {
        val running=mutableListOf("a","b","c");val slots=WorkerSlots({running.toList()},{3})
        try {slots.reserve("d",StartKind.launch);fail("No ordinary slot")}catch(_:Later){}
        slots.reserve("human",StartKind.person);assertEquals(4,slots.used());assertTrue(slots.launches()<=0)
        try {slots.reserve("second-human",StartKind.person);fail("Only one extra slot")}catch(_:Later){}
        slots.free("human");slots.reserve("second-human",StartKind.person);assertEquals(4,slots.used())
    }
    @Test fun concurrentReservationsCannotTakeTheSameLastSlot() {
        val slots=WorkerSlots({emptyList()},{1});val start=CountDownLatch(1);val accepted=AtomicInteger()
        val pool=Executors.newFixedThreadPool(4)
        try {
            val calls=(1..8).map {id->pool.submit {start.await();try {slots.reserve(id.toString(),StartKind.launch);accepted.incrementAndGet()}catch(_:Later){}}}
            start.countDown();calls.forEach {it.get(3,TimeUnit.SECONDS)}
            assertEquals(1,accepted.get());assertEquals(1,slots.used())
        } finally {pool.shutdownNow();check(pool.awaitTermination(3,TimeUnit.SECONDS))}
    }
}
