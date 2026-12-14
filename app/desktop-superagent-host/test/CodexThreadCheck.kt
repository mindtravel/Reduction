package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.plugin.model.support.codex.CodexModelSession
import com.mindtravel.reduction.runtime.api.CancelSignal
import java.io.File

/** Opt-in Windows protocol check. Stops before submitting any conversation or tool declaration. */
object CodexThreadCheck {
    @JvmStatic fun main(args: Array<String>) {
        val executable = File(requireNotNull(System.getenv("REDUCTION_CODEX_EXE")))
        check(CodexRole("fixture",executable.path,"fixture").installed)
        fun prepare() = CodexModelSession(executable,com.mindtravel.reduction.runtime.model.ModelCapabilities.unknown).use { session ->
            val signal = CancelSignal()
            val flags = session.withServer(signal,emptyList(),20) { it.isolationOverrides() }
            session.withServer(signal,flags,20) { it.prepareThread() }
        }
        val router = prepare()
        val worker = prepare()
        check(router.isNotBlank() && worker.isNotBlank() && router != worker) { "CR01 distinct threads required" }
        println("PASS CR01 two distinct read-only ChatGPT threads, no turn submitted")
    }
}
