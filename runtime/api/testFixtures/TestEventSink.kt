package com.mindtravel.reduction.runtime.api.events

/** The one event sink tests use; it records every event and lets a test add one side effect. */
open class TestEventSink(
    val events: MutableList<NativeEvent> = mutableListOf(),
    private val onEvent: (NativeEvent) -> Unit = {},
) : EventSink {
    override fun emit(event: NativeEvent) {
        events += event
        onEvent(event)
    }
}
