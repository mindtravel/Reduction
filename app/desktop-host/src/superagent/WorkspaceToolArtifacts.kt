package com.mindtravel.reduction.app.desktophost.superagent

import com.mindtravel.reduction.runtime.tool.ToolWorkRecord
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntime
import com.mindtravel.reduction.plugin.harness.superagent.core.key
import java.io.File
import org.json.JSONObject

/** Persist only tool artifact metadata. Identity and source text come from the running workspace. */
internal fun workspaceToolArtifacts(runtime: WorkspaceRuntime, project: String, root: String, owner: String,
                                    goal: () -> String, checkCurrent: () -> Unit): ToolWorkRecord {
    val identity = key("work-artifacts", runtime.config.workspace.bindingId, owner)
    val record = "work-artifacts:" + identity
    val directory = File(runtime.config.stateDirectory, "work-artifacts/" + identity)
    fun read(goalText: String): JSONObject {
        val stored = runtime.store.get(record)
        require(stored == null || stored is JSONObject) { "Invalid workspace tool artifact record" }
        val view = if (stored == null) JSONObject() else JSONObject(stored.toString())
        return view.put("id", owner).put("project", project).put("root", root).put("goal", goalText)
    }
    return ToolWorkRecord(directory, current = {
        checkCurrent()
        read(goal())
    }, update = { edit ->
        checkCurrent()
        val goalText = goal()
        runtime.store.atomic {
            val view = read(goalText)
            edit(view)
            val artifacts = JSONObject(view.toString())
            for (field in listOf("id", "project", "root", "goal")) artifacts.remove(field)
            runtime.store.set(record, artifacts)
            view
        }
    })
}
