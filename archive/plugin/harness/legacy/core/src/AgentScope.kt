package com.mindtravel.reduction.plugin.harness.legacy.core

object AgentScope {

    fun parse(raw: String?): List<String> =
        raw.orEmpty()
            .split('\n', ',', '，', '；', ';')
            .map { it.trim().trim('`', '"', '\'') }
            .filter { it.isNotEmpty() }
            .map(::normalize)
            .distinct()

    fun normalize(item: String): String =
        item.trim().removePrefix("./").replace(Regex("/{2,}"), "/").trimEnd('/')

    private val lineRange = Regex("""[:：]\d+(?:-\d+)?$""")
    private val drivePath = Regex("""^[a-zA-Z]:/.*""")

    private fun path(folder: String, declared: String): String {
        val file = declared.replace('\\', '/').replace(lineRange, "")
        val joined = if (file.startsWith("/") || drivePath.matches(file)) file else "${folder.replace('\\', '/')}/$file"
        val parts = ArrayDeque<String>()
        for (part in joined.split('/')) {
            when (part) {
                "", "." -> Unit
                ".." -> if (parts.isNotEmpty() && parts.last() != "..") parts.removeLast() else parts.addLast(part)
                else -> parts.addLast(part)
            }
        }
        val result = parts.joinToString("/", prefix = if (joined.startsWith("/")) "/" else "")
        return if (drivePath.matches(joined)) result.lowercase(java.util.Locale.ROOT) else result
    }

    fun shared(one: List<String>, other: List<String>, folder: String = ".", otherFolder: String = folder): List<String> {
        val paths = other.map { path(otherFolder, it) }
        return one.filter { item ->
            val declared = path(folder, item)
            paths.any { it == declared || it.startsWith(declared.trimEnd('/') + "/") || declared.startsWith(it.trimEnd('/') + "/") }
        }.distinct()
    }

    fun overlaps(one: List<String>, other: List<String>): Boolean = shared(one, other).isNotEmpty()
}
