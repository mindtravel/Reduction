package com.mindtravel.reduction.runtime.api.io

/**
 * Names that older releases wrote and current code still has to recognise. Every row keeps
 * the last release that used the old spelling, so a previous-release sample can prove it.
 */
object RetiredNames {
    data class Row(val name: String, val replacement: String, val lastRelease: String)

    private val table: Map<String, List<Row>> = mapOf(
        "role" to listOf(
            Row("chief", "orchestrator", "1.0.159"),
            Row("staff", "worker", "1.0.159")
        ),
        "path" to listOf(
            Row("workspace-chiefs/card-libraries", "workspaces/card-libraries", "1.0.161")
        )
    )

    fun rows(domain: String): List<Row> = table[domain].orEmpty()

    fun of(domain: String): Map<String, String> = rows(domain).associate { it.name to it.replacement }
}
