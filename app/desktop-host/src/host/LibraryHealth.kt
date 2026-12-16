package com.mindtravel.reduction.app.desktophost.host

import java.io.File

/**
 * Whether this launch opened the personal library through its one open path
 * ([com.mindtravel.reduction.plugin.standard.cards.openPersonalLibrary]: integrity checks, the
 * legacy-import refusal and the card-format migration all run there first). Automatic cleanup asks
 * this flag instead of inspecting the database itself, so a missing, empty, restoring or
 * half-migrated library can never look healthy to it.
 */
class LibraryHealth {
    @Volatile private var opened = false

    val isOpen: Boolean get() = opened

    /**
     * Called once the open path returned. A recovery folder or a database that is missing or empty
     * means this launch did not open a finished library, so the flag stays false.
     */
    fun confirmOpened(directory: File) {
        val database = File(directory, DataDirectoryManifest.entry("library-core").paths.first())
        val recovery = File(directory, DataDirectoryManifest.entry("library-recovery").paths.first())
        opened = database.isFile && database.length() > 0L && !recovery.exists()
    }
}
