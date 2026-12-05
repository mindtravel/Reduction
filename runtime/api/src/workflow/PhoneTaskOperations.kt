package com.mindtravel.reduction.runtime.api.workflow

/**
 * The operation names the paired phone and its desktop exchange over `workspace-control-v1`.
 *
 * This table is the single definition both sides read. The desktop derives the names it routes
 * through its read and control branches from it, and the Android controller derives the names it
 * may send. [desktopAccepts] and [phoneSends] intentionally differ today: a desktop-only read is
 * kept until the phone sends it too, and the difference is pinned by a test so neither side can
 * drift alone.
 *
 * This table is not part of [WorkspaceAssistantProtocol.SHAPE_DIGEST]: that digest covers the
 * inner tool declarations, while these names belong to the outer control protocol. See
 * docs/app/desktop-host/phone-workspace-protocol.md.
 */
object PhoneTaskOperations {
    enum class Kind { READ, CONTROL }

    data class Operation(
        val name: String,
        val kind: Kind,
        /** The desktop dispatches this name through its explicit read branch. */
        val desktopRead: Boolean = false,
        /** The desktop dispatches this name through its generic control branch. */
        val desktopControl: Boolean = false,
        /** The desktop handles this control name in its dedicated panel or answer branch. */
        val desktopSpecialControl: Boolean = false,
        /** The desktop accepts this read name only through its fallback read branch. */
        val desktopFallbackRead: Boolean = false,
        /** The current Android controller may send this name through `readTasks`. */
        val phoneSends: Boolean = false,
        /** The current Android controller sends this name through a dedicated internal call. */
        val phoneInternal: Boolean = false,
    ) {
        val desktopAccepts: Boolean
            get() = desktopRead || desktopControl || desktopSpecialControl || desktopFallbackRead
    }

    val operations: List<Operation> = listOf(
        Operation("directory", Kind.READ, desktopRead = true, phoneSends = true),
        Operation("workspaces", Kind.READ, desktopRead = true),
        Operation("topics", Kind.READ, desktopRead = true, phoneSends = true),
        Operation("tasks", Kind.READ, desktopRead = true, phoneSends = true),
        Operation("list", Kind.READ, desktopRead = true),
        Operation("order", Kind.READ, desktopRead = true, phoneSends = true),
        Operation("receipt", Kind.READ, desktopRead = true),
        Operation("report", Kind.READ, desktopRead = true),
        Operation("read-result", Kind.READ, desktopRead = true),
        Operation("order-review-material", Kind.READ, desktopRead = true, phoneSends = true),
        Operation("frozen-card-page", Kind.READ, desktopRead = true, phoneSends = true),
        Operation("task-original", Kind.READ, desktopRead = true, phoneSends = true),
        Operation("report-page", Kind.READ, desktopRead = true, phoneSends = true),
        Operation("detail", Kind.READ, desktopRead = true, phoneSends = true),
        Operation("record", Kind.READ, desktopRead = true, phoneSends = true),
        Operation("questions", Kind.READ, desktopRead = true, phoneSends = true),
        Operation("chief-briefing", Kind.READ, desktopRead = true, phoneSends = true),
        Operation("chief-question-scope", Kind.READ, desktopFallbackRead = true, phoneInternal = true),
        Operation("register-question", Kind.READ, desktopFallbackRead = true, phoneInternal = true),
        Operation("cancel", Kind.CONTROL, desktopControl = true, phoneSends = true),
        Operation("retry", Kind.CONTROL, desktopControl = true, phoneSends = true),
        Operation("resume", Kind.CONTROL, desktopControl = true, phoneSends = true),
        Operation("panel", Kind.CONTROL, desktopSpecialControl = true, phoneSends = true),
        Operation("answer", Kind.CONTROL, desktopSpecialControl = true, phoneSends = true),
    )

    private fun names(predicate: (Operation) -> Boolean): Set<String> =
        operations.filter(predicate).mapTo(linkedSetOf()) { it.name }

    /** Names the desktop routes through its explicit read branch. */
    val desktopRead: Set<String> = names { it.desktopRead }

    /** Names the desktop routes through its generic control branch. */
    val desktopControl: Set<String> = names { it.desktopControl }

    /** Every named operation the desktop accepts today. */
    val desktopAccepts: Set<String> = names { it.desktopAccepts }

    /** Names the current Android controller may send through `readTasks`. */
    val phoneSends: Set<String> = names { it.phoneSends }

    /** Names the current Android controller sends through dedicated internal calls. */
    val phoneDedicated: Set<String> = names { it.phoneInternal }
}
