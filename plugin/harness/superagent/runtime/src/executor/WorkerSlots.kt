/* Port of WorkerSlots in pinned SuperAgent executor/dsh.ts. MIT; see bundled license. */
package com.mindtravel.reduction.plugin.harness.superagent.runtime.executor

import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Later

enum class StartKind { launch, wake, person }

/** Startup reservations and live/background workers share the upstream capacity rule. */
class WorkerSlots(private val running: () -> List<String>, private val max: () -> Int) {
    private val starting=linkedMapOf<String,StartKind>()
    @Synchronized fun used(): Int=(running()+starting.keys).toSet().size
    @Synchronized fun launches(): Int {
        val wakes=starting.filterValues { it!=StartKind.launch }.keys
        return max()-(running()+wakes).toSet().size
    }
    @Synchronized fun reserve(ticketId: String, by: StartKind) {
        if(ticketId in starting)return
        if(used()>=max()+(if(by==StartKind.person)1 else 0))throw Later("No worker slot is free")
        starting[ticketId]=by
    }
    @Synchronized fun free(ticketId: String) { starting.remove(ticketId) }
}
