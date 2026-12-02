package com.mindtravel.reduction.app.desktophost.host

object WorkspaceFolderPicker {
    fun choose(initial: String, ownerWindow: Long?): String? = DesktopRuntime.platform.files.chooseFolder(initial, ownerWindow)
}
