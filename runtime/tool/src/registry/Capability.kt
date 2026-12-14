package com.mindtravel.reduction.runtime.tool.registry

import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan
import com.mindtravel.reduction.runtime.api.model.ChatImage
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.loading.tool.CapabilityProvider
import com.mindtravel.reduction.runtime.loading.tool.CapabilityResource
import com.mindtravel.reduction.runtime.loading.tool.CapabilityRisk
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import org.json.JSONObject

/**
 * One callable thing the model may ask for, whatever produced it. It is the single description
 * used for declaration, authorization, confirmation, failure classification and execution.
 */
class Capability internal constructor(
    val name: String,
    private val declared: () -> ToolSpec,
    val risk: CapabilityRisk,
    val resources: Set<CapabilityResource>,
    val provider: CapabilityProvider,
    val timeoutMillis: Long?,
    /** The card tool and the tool that reads long results hand their whole answer over as it is. */
    val keepsWholeResult: Boolean,
    private val picturesOf: () -> List<ChatImage> = { emptyList() },
    private val describeCall: (String) -> String = { name },
    val diagnosticPluginId: String? = null,
    val execute: (String, DiagnosticSpan?) -> ToolExecution
) {
    /** Read from the live tool so a grant change is reflected without rebuilding the registry. */
    val declaration: ToolSpec get() = declared()

    /** Pictures that belong to the answer the tool has just given. */
    fun pictures(): List<ChatImage> = picturesOf()

    /** One short line saying what this call does, when the assistant did not say so itself. */
    fun describe(argumentsJson: String): String = describeCall(argumentsJson)

    init {
        require(name.isNotBlank()) { "能力名不能为空" }
        require(name == declared().name) { "能力名与声明不一致：$name" }
        timeoutMillis?.let { require(it > 0) { "能力超时必须为正数：$name" } }
    }
}

/**
 * Approves or refuses one capability before it runs. Returning false refuses it; an implementation
 * may also throw to carry the exact reason. It never executes anything itself.
 */
fun interface CapabilityAuthorizer {
    fun authorize(capability: Capability, arguments: JSONObject): Boolean

    companion object {
        val ALLOW: CapabilityAuthorizer = CapabilityAuthorizer { _, _ -> true }
    }
}

/** Asks the user before an irreversible capability runs. Defaults to allowing. */
fun interface ConfirmationGate {
    fun confirm(capability: Capability, arguments: JSONObject): Boolean

    companion object {
        val ALLOW: ConfirmationGate = ConfirmationGate { _, _ -> true }
    }
}
