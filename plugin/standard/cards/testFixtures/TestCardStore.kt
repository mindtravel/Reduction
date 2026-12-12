package com.mindtravel.reduction.plugin.standard.cards



fun testCards(directory: java.io.File): CardRepository =
    CardRepository(com.mindtravel.reduction.data.storage.library.PersonalStore(
        com.mindtravel.reduction.data.storage.JdbcLedger(java.io.File(directory,"personal.sqlite3"))),directory)
