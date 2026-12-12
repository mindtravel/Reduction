package com.mindtravel.reduction.platform.relaysupervisor

object SleepMain {
    @JvmStatic
    fun main(args: Array<String>) {
        val millis = args.firstOrNull()?.toLongOrNull() ?: 60_000L
        Thread.sleep(millis)
    }
}
