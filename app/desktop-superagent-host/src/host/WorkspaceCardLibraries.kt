package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.runtime.api.io.RetiredNames
import java.io.File
import java.io.IOException

/**
 * Returns the folder for one workspace card library. A library left at the retired 1.0.161 path
 * is moved to the current path on first open; the rest of that retired data directory is never
 * read or changed.
 */
internal fun workspaceCardLibrary(
    data: File,
    id: String,
    report: (String) -> Unit,
    move: (File, File) -> Unit = ::renameDirectory
): File {
    val retired = RetiredNames.rows("path").single()
    val old = File(data, retired.name + "/" + id)
    val current = File(data, retired.replacement + "/" + id)
    val oldExists = old.exists()
    val currentExists = current.exists()
    return when {
        oldExists && currentExists -> {
            report("工作区卡片库同时存在于新旧位置，使用新位置：" + current.path + "；旧位置保留：" + old.path)
            current
        }
        currentExists -> current
        oldExists -> try {
            move(old, current)
            current
        } catch (failure: Exception) {
            report("工作区卡片库移动失败，本次从旧位置打开：" + old.path + "（" + failure.javaClass.simpleName + "）")
            old
        }
        else -> {
            if (!current.isDirectory && !current.mkdirs() && !current.isDirectory)
                throw IOException("无法创建工作区卡片库目录：" + current.path)
            current
        }
    }
}

private fun renameDirectory(source: File, target: File) {
    val parent = requireNotNull(target.parentFile) { "工作区卡片库目标目录无效：" + target.path }
    if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory)
        throw IOException("无法创建工作区卡片库目录：" + parent.path)
    if (!source.renameTo(target)) throw IOException("无法移动工作区卡片库：" + source.path + " -> " + target.path)
}
