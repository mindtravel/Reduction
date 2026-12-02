package com.mindtravel.reduction.runtime.api.tasks

/** Persisted display lineage alone does not grant a child authority to close its ancestor. */
enum class TaskRelation { Original, Retry, IndependentReview, Evidence, Replacement, Child, Unclassified }

fun taskRelation(previous: Int, reviewOf: Int, parent: Int, relation: String, verifiedEvidence: Boolean): TaskRelation = when {
    reviewOf > 0 -> TaskRelation.IndependentReview
    verifiedEvidence || relation == "evidence" -> TaskRelation.Evidence
    previous > 0 -> TaskRelation.Retry
    parent <= 0 -> TaskRelation.Original
    relation == "child" -> TaskRelation.Child
    relation == "replacement" -> TaskRelation.Replacement
    else -> TaskRelation.Unclassified
}

enum class BacklogState(val label: String) {
    Pending("待执行"), Running("执行中"), Blocked("受阻"), NeedsRework("待返工"),
    AwaitingReview("待验收"), Accepted("已验收"), Cancelled("已取消")
}
