package com.mindtravel.reduction.app.desktophost.host

import java.io.File

internal fun copyCardExport(file: File, usePublishedFile: Boolean = false): Boolean =
    DesktopRuntime.platform.files.copyCardExport(file, usePublishedFile)

