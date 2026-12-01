package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.core.settings.AppSettings

/** The actual project mount and nested project exclusions used by native file tools. */
data class WorkspaceDirectoryAccess(val root:String,val writable:Boolean,val excluded:List<String>) {
    companion object {
        fun read(project:String,settings:AppSettings):WorkspaceDirectoryAccess? {
            val grant=settings.agentDirectories.singleOrNull{it.projectId==project} ?: return null
            val root=CompanyHost.platform.localPath(grant.path).canonicalFile.toPath()
            val excluded=settings.agentDirectories.filter{it.projectId.isNotBlank() && it.projectId!=project}
                .map{CompanyHost.platform.localPath(it.path).canonicalFile.toPath()}.filter{it.startsWith(root)}
                .map{it.toString()}.distinct().sorted()
            return WorkspaceDirectoryAccess(root.toString(),grant.writable,excluded)
        }
    }
}
