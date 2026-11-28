package com.mindtravel.reduction.harness

/** The immutable delivery that a human or an independent staff member is being asked to review. */
data class ReviewTarget(
    val taskId: String,
    val reviewId: String,
    val deliveryRevision: Long,
    val criteria: List<String>
)

enum class BlockReason {
    REVIEW_HANDOFF_INCOMPLETE, INVALID_OUTPUT, OUTPUT_NOT_WRITABLE, PREFLIGHT_UNAVAILABLE,
    GIT_METADATA_SCOPE_DENIED, INVALID_EXECUTOR_PROFILE, WORKSPACE_ISOLATION_UNAVAILABLE,
    EXECUTOR_ROUTE_UNAVAILABLE, TOOL_UNAVAILABLE, ANDROID_DEVICE_NOT_READY
}
enum class Route { Upstream, Launcher }
data class DispatchBlock(val reason: BlockReason, val route: Route, val detail: String)

sealed interface TaskSpecification
data object ReadReport : TaskSpecification
data class WriteWorkspace(val files: List<String>) : TaskSpecification
data class ProduceArtifacts(val outputs: List<String>) : TaskSpecification
data class ReviewDelivery(val target: ReviewTarget) : TaskSpecification

sealed interface WriteSelection {
    val text: String
    data class Exact(override val text: String) : WriteSelection
    data class Glob(override val text: String) : WriteSelection
    companion object {
        fun parse(text: String): WriteSelection =
            if ('*' in text || '?' in text) Glob(text) else Exact(text)
    }
    fun protectedMetadata(): Boolean = text.replace('\\', '/').split('/').any {
        it.equals(".git", ignoreCase = true) || it.matches(Regex("(?i)\\.?git~[0-9]+"))
    }
}

/** Shared validation of the handoff. The adapter supplies exact, probed destinations before launch. */
fun TaskSpecification.blockingIssue(): DispatchBlock? = when (this) {
    ReadReport -> null
    is WriteWorkspace -> if (files.isEmpty()) {
        DispatchBlock(BlockReason.INVALID_OUTPUT, Route.Upstream, "写入任务缺少文件范围")
    } else null
    is ProduceArtifacts -> {
        val invalid = outputs.firstOrNull { !isArtifactPath(it) }
        when {
            outputs.isEmpty() -> DispatchBlock(BlockReason.INVALID_OUTPUT, Route.Upstream, "未声明产物路径")
            invalid != null -> DispatchBlock(BlockReason.INVALID_OUTPUT, Route.Upstream, "无效的产物相对路径：$invalid")
            outputs.map { it.lowercase() }.distinct().size != outputs.size ->
                DispatchBlock(BlockReason.INVALID_OUTPUT, Route.Upstream, "声明了同名产物")
            else -> null
        }
    }
    is ReviewDelivery -> {
        val missing = buildList {
            if (target.taskId.isBlank() || target.reviewId.isBlank()) add("原单和复核对象")
            if (target.deliveryRevision <= 0) add("交付版本")
            if (target.criteria.isEmpty() || target.criteria.any { it.isBlank() }) add("逐项验收标准")
        }
        if (missing.isEmpty()) null else DispatchBlock(BlockReason.REVIEW_HANDOFF_INCOMPLETE, Route.Upstream, missing.joinToString("、"))
    }
}

/** The collector on all hosts accepts files directly inside one attempt's result directory. */
private val portableFileName = Regex("[A-Za-z0-9_.-]+")
private val windowsDevice = Regex("(?i)(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])")

fun isArtifactPath(path: String): Boolean {
    val name = path.removePrefix("result/")
    return name != path && portableFileName.matches(name) && !name.endsWith(".") &&
        !windowsDevice.matches(name.substringBefore('.'))
}

fun ProduceArtifacts.checkOutputs(probe: (String) -> Boolean): DispatchBlock? {
    blockingIssue()?.let { return it }
    val missing = outputs.firstOrNull { !probe(it) } ?: return null
    return DispatchBlock(BlockReason.OUTPUT_NOT_WRITABLE, Route.Launcher, missing)
}
