package com.mindtravel.reduction.checks.desktopwindows.support

import com.mindtravel.reduction.app.desktophost.host.DesktopSettings

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.plugin.standard.settings.LibrarySettings
import com.mindtravel.reduction.data.storage.library.PersonalStore
import java.io.File

/** Isolated source-test setup only. This entry is never packaged in the application. */
object SettingsFixture {
    @JvmStatic fun main(args: Array<String>) {
        require(args.size == 3 && args[0] in setOf("read", "write"))
        val config = File(args[1]).absoluteFile
        val data = File(args[2]).absoluteFile
        check(data.isDirectory || data.mkdirs())
        val repository = DesktopSettings(config, LibrarySettings(PersonalStore(JdbcLedger(File(data,"personal.sqlite3")))))
        if (args[0] == "write") {
            val input = System.`in`.bufferedReader(Charsets.UTF_8).readText()
            repository.save(AppSettings.fromJson(input), repository.load())
        }
        print(repository.loadForUi())
    }
}
