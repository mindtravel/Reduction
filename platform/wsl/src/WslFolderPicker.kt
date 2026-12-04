package com.mindtravel.reduction.platform.wsl

import java.io.File
import java.util.concurrent.FutureTask
import java.util.concurrent.atomic.AtomicBoolean
import javax.swing.JFileChooser
import javax.swing.SwingUtilities

internal object WslFolderPicker {
    private val showing = AtomicBoolean()

    fun choose(initial: String, localPath: (String) -> File): String? = guarded {
        val start = initial.takeIf(String::isNotBlank)?.let(localPath)?.takeIf { it.isAbsolute && it.isDirectory }
        checkPath(chooseLinuxFolder(start))
    }

    private fun guarded(action: () -> String?): String? {
        check(showing.compareAndSet(false,true)) { "文件夹选择器已打开" }
        return try { action() } finally { showing.set(false) }
    }

    private fun checkPath(dir: File?): String? {
        if (dir == null) return null
        check(dir.isAbsolute && dir.isDirectory) { "所选文件夹不可用" }
        return dir.canonicalPath
    }

    private fun chooseLinuxFolder(start: File?): File? {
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
}
