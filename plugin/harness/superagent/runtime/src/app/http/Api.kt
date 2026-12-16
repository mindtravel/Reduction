/* Native transport boundary for pinned SuperAgent app/api.ts and http.ts. */
package com.mindtravel.reduction.plugin.harness.superagent.runtime.app.http

import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.PromptVariable
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.RuntimePrompts
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.RuntimeSettings
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SettingsInvocation
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views.SetupState
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views.ViewHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views.wire
import com.mindtravel.reduction.plugin.harness.superagent.core.EngineForPeople
import com.mindtravel.reduction.plugin.harness.superagent.core.NativeData
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.jsonText
import com.mindtravel.reduction.plugin.harness.superagent.runtime.infra.Health
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.PolicyJson
import java.util.concurrent.CompletionStage
import org.json.JSONObject

/** Encoded relative path after /orchestrator/api/; query is already URL-decoded. */
data class ApiRequest(val method: String, val path: String, val query: Map<String,String> = emptyMap(), val body: String? = null)
/** null body means transport-empty; use JSONObject.NULL for an explicit JSON null. */
data class ApiResponse(val status: Int, val body: Any?, val headers: Map<String,String> = mapOf(
    "content-type" to "application/json; charset=utf-8", "cache-control" to "no-store", "x-content-type-options" to "nosniff")) {
    fun jsonText(): String = if(body==null) "" else PolicyJson.stringify(wire(body))
}
data class HttpMachine(val stateDir: String, val promptMaxChars: Int, val admissionContextMaxPages: Int, val admissionContextTimeoutMs: Long, val taskRoot: String = stateDir)
class ApiSetupError(val problem: NativeData, message: String): IllegalStateException(message)
data class ApiIssue(val path: String, val message: String)
class ApiValidationError(val issues: List<ApiIssue>): IllegalArgumentException("Invalid settings: "+issues.joinToString(", "){it.path})

/**
 * HttpHost's original responsibilities. Platform authentication/scope is carried by
 * invocation; control serializes synchronous Store/Engine work, never waits for a future.
 */
interface HttpHost: ViewHost {
    val prompts: RuntimePrompts
    val settings: RuntimeSettings
    val engine: EngineForPeople
    val ready: CompletionStage<*>
    val masterId: String
    val machine: HttpMachine
    val health: Map<String,Health>
    val sourceLinks: Map<String,String>
    fun configured(): Boolean
    /** Actual resolved upstream-shaped deployment facts; never a fabricated healthy setup. */
    fun setupState(): SetupState
    fun executorActiveCount(): Int
    fun ticketEnvironment(ticket: Ticket): List<PromptVariable>
    fun checkSetup()
    fun requestPass()
    fun models(): CompletionStage<Any>
    /** Same JSON shape as Sessions.status(): pending notices and actual session revisions. */
    fun sessionStatus(): JSONObject
    fun contextDelivery(name: String): CompletionStage<String>
    /** Use RuntimeServices.savePrompts so notification enqueue/confirmation remains real. */
    fun savePrompts(config: NativeData, baseRevision: Long, invocation: SettingsInvocation): CompletionStage<JSONObject>
    fun <T> control(invocation: SettingsInvocation, action: () -> T): CompletionStage<T>
}

val TICKET_FILTERS = listOf("open","person","working","idle","ended")
val THREAD_FILTERS = listOf("subscribed","evaluating","recent","all")
val MANAGEMENT_ROUTES = listOf(
    "GET state","GET overview","GET search","GET sources","GET settings","POST sources/:id/labels",
    "GET threads","GET threads/:key","POST threads/:key/unsubscribe","POST triggers/:id/requeue",
    "GET decisions","POST decisions/:id/dismiss","GET tickets","GET tickets/:id","POST tickets/:id/retry","POST tickets/:id/stop",
    "POST executor/pause","PUT settings/:block","GET policy/history","POST policy-sync/:id","POST setup/check","GET models",
    "GET prompts","PUT prompts","POST prompts/preview")
