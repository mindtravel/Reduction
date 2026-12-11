package com.mindtravel.reduction.runtime.loading.tool

/** A conversation tool that owns the terminal answer and declares its own fields. */
interface StructuredReplyTool : ChatTool {
    override val metadata: CapabilityMetadata get() = CapabilityMetadata(provider = CapabilityProvider.HARNESS)
}
