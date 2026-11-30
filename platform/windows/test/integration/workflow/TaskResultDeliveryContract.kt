package com.mindtravel.reduction.desktop

import java.nio.file.Files

/** Run only result publication and artifact-source regressions in a disposable store. */
object TaskResultDeliveryContract {
    @JvmStatic fun main(args: Array<String>) {
        val temp = Files.createTempDirectory("reduction-result-contract-").toFile()
        try {
            val artifacts = verifyWorkspaceArtifacts(temp)
            verifyChiefNotifications(temp)
            println("PASS result publication keeps exact report revisions and historical artifact references")
            println(org.json.JSONObject().put("artifactTraces",artifacts))
        } finally { temp.deleteRecursively() }
    }
}
