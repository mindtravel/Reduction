package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.plugin.standard.cards.openPersonalLibrary
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import java.io.File

object DesktopCardLibrary {
    internal fun openStore(data: File) = openPersonalLibrary(data) { JdbcLedger(File(data, "personal.sqlite3")) }

    @JvmStatic fun open(data: File): CardRepository = CardRepository(openStore(data), File(data, "cards"))
}
