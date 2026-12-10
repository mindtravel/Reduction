package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.runtime.chat.diagnostics.TurnReplay
import com.mindtravel.reduction.runtime.api.settings.RoleModels
import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONArray
import org.json.JSONObject

internal class WorkspaceModelDiagnostics(
    private val roles: () -> RoleModels,
    private val observation: (SessionInfo?, String, JSONObject) -> Unit
) {
    private val modelSecrets = ConcurrentHashMap.newKeySet<String>()

    fun register(apiKey: String, context: DiagnosticSpan) {
        apiKey.takeIf(String::isNotBlank)?.let(modelSecrets::add)
        context.registerSecrets(apiKey)
    }

    fun failureDetail(failure: Throwable): String {
        runCatching { roles() }.getOrNull()?.let { roles ->
            listOf(roles.assistant, roles.orchestrator, roles.worker).flatMap { it.apis.values }
                .map { it.key }.filter(String::isNotBlank).forEach(modelSecrets::add)
        }
        val detail = (failure as? HostFailureException)?.failure?.detail
            ?: failure.message ?: failure.javaClass.simpleName
        return (listOf("") + modelSecrets.sortedByDescending(String::length)).fold(detail) { text, secret ->
            TurnReplay.Redactor(secret).safe(text) as String
        }
    }

    fun modelRequest(info:SessionInfo,input:ModelInput) {
        observation(info,"model.request",JSONObject().put("requestId",input.diagnosticRequestId)
            .put("sources",input.diagnosticSources).put("messages",input.messages.size).put("tools",JSONArray(input.tools.map{it.name})))
    }
}
