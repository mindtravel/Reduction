package com.mindtravel.reduction.plugin.harness.superagent.runtime.executor

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Effects
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Store
import com.mindtravel.reduction.plugin.harness.superagent.core.EngineForExecutor
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.Trigger
import com.mindtravel.reduction.plugin.harness.superagent.runtime.infra.HealthEntry
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SuperAgentSettings
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.WorkerSessions
import java.util.concurrent.CompletionStage
import java.util.concurrent.ScheduledExecutorService

class PrepareFailed(message: String, cause: Throwable? = null) : RuntimeException(message,cause)
data class WorkerRelay(val id: String,val text: String,val ticketId: String?=null,val ready: Boolean=false)
data class ExecutorTiming(val prepareTimeoutMs:Long=600_000,val transientBackoffMs:Long=15_000,
    val shutdownStopMs:Long=10_000,val slotWaitMs:Long=5_000)

/** Adapter executes the configured prepare command, creates/verifies the worker directory, and removes only an empty failed preparation. */
interface WorkspaceDirectories {
    fun exists(directory: String): CompletionStage<Boolean>
    fun verifyExisting(directory: String, signal: CancelSignal): CompletionStage<Unit> = completedExecutor(Unit)
    fun prepare(directory: String,command: String,environment: Map<String,String>,signal: CancelSignal,timeoutMs:Long): CompletionStage<Unit>
}

/** All callbacks and domain commands run on the same serialized workspace control executor. */
interface WorkspaceExecutorHost {
    val store: Store
    val effects: Effects
    val engine: EngineForExecutor
    val sessions: WorkerSessions
    val background: WorkerBackground
    val directories: WorkspaceDirectories
    val control: ScheduledExecutorService
    val lifetime: CancelSignal
    val health: HealthEntry
    val stateDirectory: String
    /** Base folder for this workspace's task work directories and drafts. */
    val taskRoot: String get() = stateDirectory
    fun settings(): SuperAgentSettings
    fun closing(): Boolean
    fun paused(): Boolean
    fun environment(ticket: Ticket): Map<String,String>
    fun deliverableGuide(kinds: List<String>): String? = null
    fun sourceLink(trigger: Trigger): CompletionStage<Map<String,String>>
    fun repliedTo(trigger: Trigger): Trigger?
    /** Uses the main Session's real, durable relay queue and the upstream report projection. */
    fun resultRelay(ticket: Ticket,state: String,text: String,replyTo: String? = null): WorkerRelay
    fun relay(value: WorkerRelay)
}
