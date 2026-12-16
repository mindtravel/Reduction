package com.mindtravel.reduction.plugin.model.codex

import com.mindtravel.reduction.runtime.model.LocalAgentEnvironment
import com.mindtravel.reduction.runtime.model.SubscriptionModelPlugin

/** The installable Codex subscription plugin: model roles and the local Codex CLI. */
class CodexPlugin : SubscriptionModelPlugin by CodexRole(
    "", System.getenv()["REDUCTION_CODEX_EXE"], null
) {
    override val id = "codex"
    override fun bind(project: String, environment: Map<String,String>): SubscriptionModelPlugin =
        CodexRole(project, environment["REDUCTION_CODEX_EXE"], LocalAgentEnvironment.project(environment))
}
