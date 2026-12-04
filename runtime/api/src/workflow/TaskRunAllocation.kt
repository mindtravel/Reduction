package com.mindtravel.reduction.runtime.api.workflow

/** Reports the assigned task number to the invocation that submitted it. */
object TaskRunAllocation {
    private val observer = ThreadLocal<(Int, String) -> Unit>()

    fun allocated(number: Int, launcher: String) { observer.get()?.invoke(number, launcher) }

    fun <T> observe(receive: (Int, String) -> Unit, block: () -> T): T {
        val previous = observer.get()
        observer.set(receive)
        return try { block() } finally {
            if (previous == null) observer.remove() else observer.set(previous)
        }
    }
}
