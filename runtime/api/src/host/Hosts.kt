package com.mindtravel.reduction.runtime.api.host

import java.io.File

interface PermissionHost {
    fun hasMicPermission(): Boolean
    fun requestMicPermission(callback: (Boolean) -> Unit)
    fun requestBluetoothPermission(callback: (Boolean) -> Unit = {})
}

interface UpdateHost {
    fun updateDirectory(): File
    fun installedApk(): File
    fun installedVersionCode(): Long
    fun verifyUpdateApk(file: File, versionCode: Int)
    fun installApk(file: File)
    suspend fun updateInstallBlockReason(): String?
}

interface ToolApprovalHost {
    fun requestToolApproval(title: String, message: String, callback: (Boolean) -> Unit)
}

/** The task a tool call belongs to, shown with a confirmation request. */
data class ToolTask(val id: String, val title: String)
