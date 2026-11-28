package com.mindtravel.reduction.feature.chat.data

internal fun testCards(directory: java.io.File): CardRepository =
    CardRepository(com.mindtravel.reduction.personal.PersonalStore(
        com.mindtravel.reduction.core.journal.JdbcLedger(java.io.File(directory,"personal.sqlite3"))),java.io.File(directory,".cards-render"))
