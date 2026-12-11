package com.mindtravel.reduction.runtime.tool.registry

import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.StructuredReplyTool
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import org.json.JSONObject

/** How much a capability can change outside the model's own context. */
enum class CapabilityRisk { READ, MUTATE, IRREVERSIBLE }

/** Host resources an authorization layer may need to grant before the capability can run. */
enum class CapabilityResource { NETWORK, PATHS, SCREEN, PROCESS }

/** Where a capability came from. The dispatcher treats every source the same way. */
enum class CapabilityProvider(val id: String) {
    PLUGIN("plugin"),
    HARNESS("harness"),
    CARD("card"),
    WORKSPACE("workspace"),
    MCP("mcp");

    companion object {
        fun fromId(id: String): CapabilityProvider = entries.firstOrNull { it.id == id } ?: PLUGIN
    }
}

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
    val execute: (String, DiagnosticSpan?) -> ToolExecution
) {
    constructor(
        declaration: ToolSpec,
        risk: CapabilityRisk = CapabilityRisk.MUTATE,
        resources: Set<CapabilityResource> = emptySet(),
        provider: CapabilityProvider = CapabilityProvider.PLUGIN,
        timeoutMillis: Long? = null,
        keepsWholeResult: Boolean = false,
        execute: (String) -> ToolExecution
    ) : this(declaration.name, { declaration }, risk, resources, provider, timeoutMillis,
        keepsWholeResult, { arguments, _ -> execute(arguments) })

    /** Read from the live tool so a grant change is reflected without rebuilding the registry. */
    val declaration: ToolSpec get() = declared()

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

/** A provider of capabilities, such as a future MCP client or a test fixture. */
fun interface CapabilitySource {
    fun capabilities(): List<Capability>
}

/** Provider, risk, resource and timeout hint for one tool. Kept out of the tool itself. */
data class CapabilityProfile(
    val provider: CapabilityProvider = CapabilityProvider.PLUGIN,
    val risk: CapabilityRisk = CapabilityRisk.MUTATE,
    val resources: Set<CapabilityResource> = emptySet(),
    val timeoutMillis: Long? = null
)

fun interface CapabilityProfiler {
    fun profile(tool: ChatTool): CapabilityProfile
}

/**
 * The default profile for the tools that already exist. It changes no tool's name or declaration;
 * it only labels how the unified dispatcher should treat the call.
 */
object CapabilityProfiles {
    private val cardText = setOf("card", "card_files", "search_cards", "read_card", "organize_cards")
    private val workspaceText = setOf(
        "shell", "read", "workspace_summary", "send_request", "read_result", "ask_workspace", "write_result"
    )
    private val readText = setOf(
        "read", "read_card", "search_cards", "web_search", "github_repository", "calculator",
        "arxiv_pdf", "alphaxiv_discover", "tailscale_config_read", "tailscale_status",
        "mika_phone_status", "capture_window"
    )
    private val irreversibleText = setOf(
        "send", "send_email", "post", "publish", "pay", "submit", "delete", "delete_file", "remove", "card.delete"
    )
    private val networkText = setOf(
        "web_search", "github", "github_repository", "arxiv_pdf", "alphaxiv_discover",
        "tailscale_status", "tailscale_config_read", "tailscale_config_write"
    )
    private val screenText = setOf("capture_window", "mika_phone_task", "mika_phone_cancel")
    private val processText = setOf("shell", "zhihu_cli", "mika_phone_task", "mika_phone_cancel")

    val DEFAULT = CapabilityProfiler { tool ->
        val name = tool.spec.name
        val provider = when {
            tool is ReadMoreTool || tool is StructuredReplyTool -> CapabilityProvider.HARNESS
            name in cardText -> CapabilityProvider.CARD
            name in workspaceText -> CapabilityProvider.WORKSPACE
            else -> CapabilityProvider.PLUGIN
        }
        val risk = when {
            name in irreversibleText -> CapabilityRisk.IRREVERSIBLE
            name in readText -> CapabilityRisk.READ
            else -> CapabilityRisk.MUTATE
        }
        val resources = buildSet {
            if (name in networkText || provider == CapabilityProvider.MCP) add(CapabilityResource.NETWORK)
            if (provider == CapabilityProvider.CARD || name in workspaceText) add(CapabilityResource.PATHS)
            if (name in screenText) add(CapabilityResource.SCREEN)
            if (name in processText) add(CapabilityResource.PROCESS)
        }
        CapabilityProfile(provider, risk, resources)
    }
}
