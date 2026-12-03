package com.mindtravel.reduction.checks.deliverybenchmarks

import java.io.File
import kotlin.system.exitProcess

/** Re-publishes PDFs and zips for an existing run: -Prun=<run directory>. */
fun main(args: Array<String>) {
    val run = args.firstOrNull()?.let(::File) ?: run {
        System.err.println("Usage: exportRunPdfs -Prun=<run directory>"); exitProcess(2)
    }
    require(run.isDirectory) { "Not a run directory: $run" }
    RunExports.publishRun(run)
}
