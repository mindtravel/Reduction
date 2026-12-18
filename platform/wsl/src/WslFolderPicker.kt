package com.mindtravel.reduction.platform.wsl

import java.io.File
import java.util.concurrent.FutureTask
import javax.swing.JFileChooser
import javax.swing.SwingUtilities

/** Shows the Swing folder dialog on a Linux desktop; null when the user cancels. */
internal fun chooseLinuxFolder(start: File?): File? {
    check(!java.awt.GraphicsEnvironment.isHeadless()) { "文件夹选择器需要 Linux 图形桌面" }
    val choose = FutureTask {
        val picker = JFileChooser(start).apply {
            dialogTitle = "选择工作区文件夹"
            fileSelectionMode = JFileChooser.DIRECTORIES_ONLY
            isAcceptAllFileFilterUsed = false
        }
        when (picker.showOpenDialog(null)) {
            JFileChooser.APPROVE_OPTION -> picker.selectedFile
            JFileChooser.CANCEL_OPTION -> null
            else -> error("无法打开系统文件夹选择器")
        }
    }
    if (SwingUtilities.isEventDispatchThread()) choose.run() else SwingUtilities.invokeLater(choose)
    return choose.get()
}
