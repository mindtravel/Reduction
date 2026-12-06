package com.mindtravel.reduction.plugin.harness.superagent.host.assistant

import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntime
import java.util.concurrent.CompletableFuture

/** Stays on Runtime control until the original has been verified and its Trigger committed. */
fun WorkspaceRuntime.submitAssistant(
    reference: AssistantMessageRef,
    brief: String,
    sourceHost: AssistantIngressHost
): CompletableFuture<AssistantIngressReceipt> = receiveFromSource { receive ->
    AssistantIngress(config.workspace, sourceHost, receive).submit(reference, brief)
}
