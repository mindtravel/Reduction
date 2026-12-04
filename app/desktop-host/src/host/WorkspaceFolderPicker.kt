package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.app.desktopsuperagent.host.DesktopRuntime

object WorkspaceFolderPicker {
    fun choose(initial: String, ownerWindow: Long?): String? = DesktopRuntime.platform.files.chooseFolder(initial, ownerWindow)
}
