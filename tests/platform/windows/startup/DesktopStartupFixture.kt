package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.core.card.openPersonalLibrary
import com.mindtravel.reduction.core.journal.JdbcLedger
import com.mindtravel.reduction.core.settings.AgentDirectory
import com.mindtravel.reduction.core.settings.LibrarySettings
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
            AgentDirectory(folder.absolutePath,false,projectId="project-$it")
        }
        settings.save(before.copy(agentDirectories=dirs),before)
        check(settings.load().agentDirectories == dirs)
    }
}
