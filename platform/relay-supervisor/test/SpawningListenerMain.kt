package com.mindtravel.reduction.platform.relaysupervisor

import java.nio.file.Paths

/** Test listener that spawns a real grandchild which keeps running after the listener dies. */
object SpawningListenerMain {
    @JvmStatic
    fun main(args: Array<String>) {
        val grandchildMillis = args.firstOrNull()?.toLongOrNull() ?: 60_000L
        val java = Paths.get(System.getProperty("java.home"), "bin", "java").toString()
        ProcessBuilder(
            java,
            "-cp",
            System.getProperty("java.class.path"),
            SleepMain::class.java.name,
            grandchildMillis.toString(),
        ).start()
        Thread.sleep(60_000)
    }
}
