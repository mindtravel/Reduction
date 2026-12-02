package com.mindtravel.reduction.app.desktop

import com.mindtravel.reduction.cards.library.openPersonalLibrary
import com.mindtravel.reduction.core.journal.JdbcLedger
import com.mindtravel.reduction.cards.library.CardRepository
import java.io.File

object DesktopCardLibrary {
    internal fun openStore(data: File) = openPersonalLibrary(data) { JdbcLedger(File(data, "personal.sqlite3")) }

    @JvmStatic fun open(data: File): CardRepository = CardRepository(openStore(data), File(data, "cards"))
}
