/* Native service boundary for pinned SuperAgent app/tools/{main,executor,tool}.ts. */
package com.mindtravel.reduction.plugin.harness.superagent.runtime.tools

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import com.mindtravel.reduction.plugin.harness.superagent.core.NativeData
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.AllowedSender
import org.json.JSONObject
import java.util.concurrent.CompletionStage

data class OrchestrationScope(val session: SessionInfo, val ticketId: String?, val assignmentId: String?)
data class OrchestrationPromptPreview(val scope: String, val orchestrator: String, val worker: String)

/**
 * Required native I/O; no permissive or fake-success defaults. Calls originate on
 * workspace control. Async mutations must keep current scope authority through
 * their commit; reads must apply the complete upstream resource permissions.
 */
interface OrchestrationServices {
    val githubLogin: String
    fun checkSession(scope: OrchestrationScope)
    /** Exact Intl.Segmenter('zh', {granularity:'word'}) isWordLike count. */
    fun wordCount(text: String): Int
    fun readResource(scope: OrchestrationScope, resource: String, offset: Long, limit: Int?, signal: CancelSignal): CompletionStage<Any?>
    fun pauseSettings(scope: OrchestrationScope, paused: Boolean): CompletionStage<JSONObject>
    /** value retains original JSON object insertion order; origin is always tool. */
    fun saveSettings(scope: OrchestrationScope, block: String, value: Any?, revision: Long, signal: CancelSignal): CompletionStage<JSONObject>
    fun syncPolicy(scope: OrchestrationScope, source: String, signal: CancelSignal): CompletionStage<List<AllowedSender>>
    fun previewPrompts(scope: OrchestrationScope, config: NativeData): OrchestrationPromptPreview
    fun cachePromptPreview(scope: OrchestrationScope, resource: String, text: String)
    fun savePrompts(scope: OrchestrationScope, config: NativeData, baseRevision: Long, signal: CancelSignal): CompletionStage<JSONObject>
    fun readPull(scope: OrchestrationScope, number: Long, signal: CancelSignal): CompletionStage<Any>
    /** In the caller's Store.atomic transaction; return refusal, or null after a real claim. No external I/O. */
    fun claimPull(scope: OrchestrationScope, ticketId: String, pull: Any): String?
    fun warn(message: String)
}
