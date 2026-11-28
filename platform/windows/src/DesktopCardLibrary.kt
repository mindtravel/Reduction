package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.core.card.openPersonalLibrary
import com.mindtravel.reduction.core.journal.JdbcLedger
import com.mindtravel.reduction.feature.chat.data.CardRepository
import java.io.File

object DesktopCardLibrary {
    internal fun openStore(data: File) = openPersonalLibrary(data) { JdbcLedger(File(data, "personal.sqlite3")) }

    @JvmStatic fun open(data: File): CardRepository = CardRepository(openStore(data), File(data, "cards"))
}
