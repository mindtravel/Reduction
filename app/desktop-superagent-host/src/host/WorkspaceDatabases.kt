package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.SuperAgentWorkspaceHost
import java.io.File

fun <R : SuperAgentWorkspaceHost> SuperAgentHarness(
    questionFile: File, activePhone: () -> String?,
    receiveAnswer: (String, String, String, String) -> Boolean, createRuntime: () -> R,
) = com.mindtravel.reduction.plugin.harness.superagent.runtime.host.SuperAgentHarness(com.mindtravel.reduction.plugin.harness.shared.QuestionStore(JdbcLedger(questionFile)),
    activePhone, receiveAnswer, createRuntime)
