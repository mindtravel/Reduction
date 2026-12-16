package com.mindtravel.reduction.app.desktophost.host

import java.io.File

/** Runs the real cleanup in a child JVM and halts after the first completed move. */
object DataDirectoryMaintenanceCrashFixture {
    @JvmStatic fun main(args: Array<String>) {
        val data = File(args[0])
        val now = args[1].toLong()
        var moves = 0
        val lease = DataDirectoryLock.acquire(data)
        val maintenance = DataDirectoryMaintenance(data, clock = { now }, libraryOpened = { true }, lease = lease,
            unfinishedTraceIds = { emptySet() }, onMoved = {
            moves++
            if (moves >= 1) Runtime.getRuntime().halt(77)
        })
        val result = maintenance.cleanup()
        println(result.toString())
        if (moves == 0) kotlin.system.exitProcess(0)
    }
}
