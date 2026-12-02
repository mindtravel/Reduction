package com.mindtravel.reduction.superagent.assistant

import com.mindtravel.reduction.superagent.app.WorkspaceRuntime
import java.util.concurrent.CompletableFuture

/** Stays on Runtime control until the original has been verified and its Trigger committed. */
fun WorkspaceRuntime.submitAssistant(
    reference: AssistantMessageRef,
    sourceHost: AssistantIngressHost
): CompletableFuture<AssistantIngressReceipt> = receiveFromSource { receive ->
    AssistantIngress(config.workspace, sourceHost, receive).submit(reference)
}
