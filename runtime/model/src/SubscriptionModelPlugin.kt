package com.mindtravel.reduction.runtime.model

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.ModelSession

/**
 * One subscription-backed local assistant program. It reports its own installation, login,
 * available models and capabilities; the host never branches on a vendor id.
 */
interface SubscriptionModelPlugin {
    val provider: String
    val name: String
    val defaultModel: String
    val installed: Boolean
    val locked: Boolean
    val unavailable: String
    /** Local agent program id shared with local-agent-control, when the same program serves both. */
    val agent: String? get() = null
    /** Changes when the installed program file or its version changes. Never an account value. */
    val programKey: String get() = ""
    /** A role may keep one opened session (and its local process) until it is closed. */
    val keepsSessionAcrossTurns: Boolean get() = false
    fun discover(signal: CancelSignal): DiscoveredModels
    fun validate(model: String, effort: String?)
    fun open(model: String, capabilities: ModelCapabilities): ModelSession
}
