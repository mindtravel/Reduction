package com.mindtravel.reduction.runtime.model

import java.io.File

/** One parser for the local agent / Codex subscription project and executable switches. */
object LocalAgentEnvironment {
    const val PROJECT = "REDUCTION_LOCAL_AGENT_PROJECT"

    fun project(env: Map<String,String> = System.getenv()): String? = env[PROJECT]
    fun enabled(project: String, env: Map<String,String> = System.getenv()): Boolean =
        project.isNotBlank() && project != "*" && project == env[PROJECT]
    fun executable(agent: String, env: Map<String,String> = System.getenv()): File? {
        val name = agent.lowercase()
        if (name == "codex") return CodexSubscription.executable(env["REDUCTION_CODEX_EXE"])
        val file = env["REDUCTION_${agent.uppercase()}_EXE"]?.let(::File) ?: return null
        return file.takeIf {
            it.isAbsolute && it.name.equals("$name.exe",ignoreCase=true) &&
                it.isFile && it.canExecute() && it.canonicalFile == it
        }
    }
}
