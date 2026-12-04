package com.mindtravel.reduction.checks.desktopwindows.legacy.management

import com.mindtravel.reduction.plugin.harness.legacy.host.staff.json
import com.mindtravel.reduction.plugin.harness.legacy.node.tasks.WorkOrders

import org.json.JSONArray
import java.io.File

/**
 * Independent JVM used by CM06. It commits the first N question archives through the real
 * owner store and then halts without writing any coordinator progress. The parent can only
 * recover by reading the owner's archived versions back from SQLite.
 */
object ManagementCrashChild {
    @JvmStatic
    fun main(args: Array<String>) {
        require(args.size == 3) { "Expected orders database, manifest and committed item count" }
        val orders = com.mindtravel.reduction.app.desktophost.host.WorkOrders(File(args[0]))
        val manifest = JSONArray(File(args[1]).readText())
        val count = args[2].toInt()
        for (index in 0 until count) orders.archive(manifest.getJSONObject(index))
        Runtime.getRuntime().halt(0)
    }
}
