package com.mindtravel.reduction.cards.testing

import com.mindtravel.reduction.cards.library.CardRepository

fun testCards(directory: java.io.File): CardRepository =
    CardRepository(com.mindtravel.reduction.personal.PersonalStore(
        com.mindtravel.reduction.core.journal.JdbcLedger(java.io.File(directory,"personal.sqlite3"))),directory)
