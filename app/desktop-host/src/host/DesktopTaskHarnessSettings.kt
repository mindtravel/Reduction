package com.mindtravel.reduction.app.desktop

import com.mindtravel.reduction.runtime.desktop.DesktopDefaults

import com.mindtravel.reduction.core.workflow.TaskHarnessSettings
import com.mindtravel.reduction.app.desktop.integrations.writePrivateText
import java.io.File
import java.nio.file.Files
import java.nio.file.NoSuchFileException

internal fun desktopTaskHarnessSettings(config: File): TaskHarnessSettings {
    val path = File(config, "task-harness.json").toPath()
    return TaskHarnessSettings(
        defaultProvider = DesktopDefaults.taskHarness,
        read = { try { Files.readString(path) } catch (_: NoSuchFileException) { null } },
        write = { writePrivateText(path, it) },
    )
}
