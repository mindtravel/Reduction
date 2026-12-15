package com.mindtravel.reduction.runtime.loading.tool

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
    DEVICE("device"),
    MCP("mcp")
}

/**
 * What a tool says about how its call must be treated. Every value defaults to the ordinary,
 * reversible case, so a tool declares only what is different about it.
 */
data class CapabilityMetadata(
    val risk: CapabilityRisk = CapabilityRisk.MUTATE,
    val resources: Set<CapabilityResource> = emptySet(),
    val provider: CapabilityProvider = CapabilityProvider.PLUGIN,
    val timeoutMillis: Long? = null,
    val keepsWholeResult: Boolean = false,
    /** A lost result may be retried because repeating this call is safe. */
    val idempotent: Boolean = false
)

/** A tool's own declaration; a tool that never overrides it gets [CapabilityMetadata]'s defaults. */
interface CapabilityDeclaring {
    val metadata: CapabilityMetadata get() = CapabilityMetadata()
}
