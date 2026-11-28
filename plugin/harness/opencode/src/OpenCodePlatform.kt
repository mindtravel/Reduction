package com.mindtravel.reduction.desktop

import java.io.File
import java.util.ServiceLoader

/** The OpenCode harness owns sessions; its host supplies path and process routing. */
interface OpenCodePlatform {
    fun localPath(path: String): File
    fun linuxCommand(arguments: List<String>, rootDirectory: Boolean): List<String>

    companion object {
        fun installed(): OpenCodePlatform = ServiceLoader.load(OpenCodePlatform::class.java).singleOrNull()
            ?: error("The desktop host must provide one OpenCode platform adapter")
    }
}
