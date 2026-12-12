package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.app.desktopsuperagent.host.DesktopRuntime

import java.io.File

internal fun copyCardExport(file: File, usePublishedFile: Boolean = false): Boolean =
    DesktopRuntime.platform.files.copyCardExport(file, usePublishedFile)

