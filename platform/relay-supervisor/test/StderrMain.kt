package com.mindtravel.reduction.platform.relaysupervisor

import kotlin.system.exitProcess

/** Test child that writes one diagnostic line to stderr and exits with the given code. */
object StderrMain {
    @JvmStatic
    fun main(args: Array<String>) {
        val code = args.getOrNull(0)?.toIntOrNull() ?: 2
        val last = args.getOrNull(1) ?: "serve.py: error: Invalid relay token"
        System.err.println("serve.py: starting")
        System.err.println(last)
        System.err.flush()
        exitProcess(code)
    }
}
