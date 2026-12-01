package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.desktop.integrations.writePrivateText
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.NoSuchFileException

/** Host-wide rather than a synced personal-library preference. */
internal class TaskHarnessSettings(config: File) {
    private val path = File(config, "task-harness.json").toPath()

    fun load(): TaskHarnessKind {
        val raw = try { Files.readString(path) } catch (_: NoSuchFileException) { return TaskHarnessKind.SUPER_AGENT }
        val value = JSONObject(raw)
        require(value.keySet() == setOf("kind")) { "任务 Harness 设置格式无效" }
        return TaskHarnessKind.parse(value.getString("kind"))
    }

    fun save(kind: TaskHarnessKind) = writePrivateText(path, JSONObject().put("kind", kind.wire).toString())
}
