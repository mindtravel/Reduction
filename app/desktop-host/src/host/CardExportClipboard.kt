package com.mindtravel.reduction.app.desktop

import java.io.File

internal fun copyCardExport(file: File, usePublishedFile: Boolean = false): Boolean =
    DesktopRuntime.platform.files.copyCardExport(file, usePublishedFile)

