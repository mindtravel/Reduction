package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.runtime.chat.diagnostics.TurnReplay
import com.mindtravel.reduction.runtime.api.settings.RoleModels
import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONArray
import org.json.JSONObject

/** One redaction registry shared by diagnostics, conversation lines and stored task failure messages. */
class ModelSecrets {
    private val values = ConcurrentHashMap.newKeySet<String>()

    fun add(value: String) {
        value.takeIf(String::isNotBlank)?.let(values::add)
    }

    fun addRoles(roles: () -> RoleModels) {
        runCatching { roles() }.getOrNull()?.let { current ->
            listOf(current.assistant, current.worker).flatMap { it.apis.values }
                .map { it.key }.filter(String::isNotBlank).forEach(values::add)
        }
    }

    fun redact(text: String): String =
        (listOf("") + values.sortedByDescending(String::length)).fold(text) { current, secret ->
            TurnReplay.Redactor(secret).safe(current) as String
        }
}

internal class WorkspaceModelDiagnostics(
    private val roles: () -> RoleModels,
    private val observation: (SessionInfo?, String, JSONObject) -> Unit,
    private val secrets: ModelSecrets = ModelSecrets()
) {
    fun register(apiKey: String, context: DiagnosticSpan) {
        secrets.add(apiKey)
        context.registerSecrets(apiKey)
    }

    fun redact(text: String): String {
        secrets.addRoles(roles)
        return secrets.redact(text)
    }

    fun failureDetail(failure: Throwable): String {
        secrets.addRoles(roles)
        val detail = (failure as? HostFailureException)?.failure?.detail
            ?: failure.message ?: failure.javaClass.simpleName
        return secrets.redact(detail)
    }

    fun modelRequest(info:SessionInfo,input:ModelInput) {
        observation(info,"model.request",JSONObject().put("requestId",input.diagnosticRequestId)
            .put("sources",input.diagnosticSources).put("messages",input.messages.size).put("tools",JSONArray(input.tools.map{it.name})))
    }
}
