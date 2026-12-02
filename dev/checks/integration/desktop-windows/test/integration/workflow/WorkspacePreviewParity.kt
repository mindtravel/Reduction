package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.tests.model.DeepSeekLiveCredential

object WorkspacePreviewParity {
    @JvmStatic fun main(args: Array<String>) {
        require(args.size == 4)
        val process = ProcessBuilder(listOf("node") + args)
        process.environment()["DEEPSEEK_API_KEY"] = DeepSeekLiveCredential.fromEnvironment()
        check(process.inheritIO().start().waitFor() == 0) { "Workspace preview parity failed" }
    }
}
