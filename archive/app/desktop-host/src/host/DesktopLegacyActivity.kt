package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.app.desktophost.host.execution.LocalShell
import com.mindtravel.reduction.plugin.harness.legacy.host.LegacyActivity
import com.mindtravel.reduction.runtime.api.pc.PcProfile
import com.mindtravel.reduction.plugin.harness.legacy.core.SshStaffExecutor
import java.io.File

internal fun desktopLegacyActivity(data: File, resourceText: (String) -> String): LegacyActivity {
    val execution = DesktopRuntime.platform.execution
    return LegacyActivity(data, resourceText, { file ->
        com.mindtravel.reduction.data.storage.RunLedgerDatabase(com.mindtravel.reduction.data.storage.JdbcLedger(file))
    }) { settings ->
        if (execution.nativeWorkspacePaths) {
            requireNotNull(execution.nativeStaffExecutor(data)) { "Missing native Staff executor" }
        } else {
            SshStaffExecutor(
                gateway = LocalShell(),
                profile = PcProfile(settings.pcHost, settings.pcPort, settings.pcUser),
                localScope = data.canonicalPath
            ) { resourceText("harness/run-agent.sh") }
        }
    }
}
