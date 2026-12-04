package com.mindtravel.reduction.checks.application.feature.chat.data

import com.mindtravel.reduction.plugin.standard.cards.CardRepository

internal fun testCards(directory: java.io.File): CardRepository =
    CardRepository(com.mindtravel.reduction.data.storage.library.PersonalStore(
        com.mindtravel.reduction.data.storage.JdbcLedger(java.io.File(directory,"personal.sqlite3"))),java.io.File(directory,".cards-render"))
