package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.feature.chat.data.CardRepository

internal fun testCards(directory: java.io.File): CardRepository =
    CardRepository(com.mindtravel.reduction.personal.PersonalStore(
        com.mindtravel.reduction.core.journal.JdbcLedger(java.io.File(directory,"personal.sqlite3"))),directory)
