package com.mindtravel.reduction.checks.desktopwindows.startup

import com.mindtravel.reduction.runtime.api.workflow.WorkspacePermission

import com.mindtravel.reduction.app.desktophost.host.DesktopSettings

import com.mindtravel.reduction.plugin.standard.cards.openPersonalLibrary
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.plugin.standard.settings.LibrarySettings
import java.io.File

object DesktopStartupFixture {
    @JvmStatic fun main(args: Array<String>) {
        val root = File(args[0])
        val data = File(root,"data").apply { mkdirs() }
        val library = openPersonalLibrary(data) { JdbcLedger(File(data,"personal.sqlite3")) }
        val settings = DesktopSettings(File(root,"config"),LibrarySettings(library))
        val before = settings.loadForEdit()
        val dirs = (1..args[1].toInt()).map {
            val folder = File(root,"project-$it").apply { mkdirs() }
            AgentDirectory(folder.absolutePath, WorkspacePermission.READ,projectId="project-$it")
        }
        settings.save(before.copy(agentDirectories=dirs),before)
        check(settings.load().agentDirectories == dirs)
    }
}
