package com.mindtravel.reduction.plugin.harness.legacy.core

import com.mindtravel.reduction.runtime.api.tasks.WorkflowState
import com.mindtravel.reduction.runtime.api.tasks.WorkflowEvent
import com.mindtravel.reduction.runtime.api.tasks.DispatchPhase
import com.mindtravel.reduction.runtime.api.tasks.DispatchEvent

/** Both diagrams come from the same edges that admit or reject runtime transitions. */
object AgentStateSpec {
    fun diagrams(): String {
        fun graph(states: List<Pair<String,String>>, edges: List<String>) = buildString {
            appendLine("<pre class=\"mermaid\">")
            appendLine("stateDiagram-v2")
            states.forEach { (id, label) -> appendLine("  state \"$label\" as $id") }
            edges.forEach { appendLine("  $it") }
            append("</pre>")
        }
        val nodes = graph(WorkflowState.entries.map { it.name to it.wire },
            WorkflowEvent.entries.flatMap { e -> e.sources.map { "${it.name} --> ${e.target.name} : ${e.label}" } })
        val attempts = graph(DispatchPhase.entries.filter { it != DispatchPhase.Archived }.map { it.name to it.wire },
            DispatchEvent.entries.flatMap { e -> e.sources.map { "${it.name} --> ${e.target.name} : ${e.label}" } })
        return "<h3>节点生命周期</h3>\n$nodes\n<h3>一次派发尝试</h3>\n$attempts"
    }

    @JvmStatic fun main(args: Array<String>) = println(diagrams())
}
