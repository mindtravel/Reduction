package com.mindtravel.reduction.checks.desktopwindows.integration.cards

import com.mindtravel.reduction.checks.desktopwindows.support.deleteThroughEditor
import com.mindtravel.reduction.checks.desktopwindows.support.moveThroughEditor

import com.mindtravel.reduction.app.desktophost.host.DesktopCardLibrary

import com.mindtravel.reduction.plugin.standard.cards.history.CardVersionStore

import com.mindtravel.reduction.data.storage.library.MessageId
import com.mindtravel.reduction.data.storage.library.PersonalMessage
import com.mindtravel.reduction.data.storage.library.Record
import java.io.File

internal fun verifyPersonalCardHistory(temp: File) {
    val directory = File(temp,"card-history-contract").apply { mkdirs() }
    val source = File(directory,"source")
    val store = DesktopCardLibrary.openStore(source)
    val cards = com.mindtravel.reduction.plugin.standard.cards.CardRepository(store, File(source, "cards"))
    val history = CardVersionStore(directory,store)
    val id = cards.create("title","before")
    val data = byteArrayOf(0,10,13,-1,37)
    val ref = cards.attach(id.value,"file.dat","application/octet-stream",data.inputStream())
    store.transaction { put(PersonalMessage(MessageId.new(),"user","private conversation",1)) }
    val first = history.checkpoint("initial")
    check(!File(directory,"cards").exists())
    check(cards.moveThroughEditor(id.value,"new title"))
    check(cards.deleteThroughEditor(id.value))
    val final = history.checkpoint("after deletion")
    check(first != final && history.checkpoint("repeat") == final)
    val old = history.readCheckpoint(first)
    check(old.messages.isEmpty())
    check((old.cards[id] as Record.Present).value.title == "title")
    check(old.blobs.getValue(ref.content).bytes().contentEquals(data))
    check(history.readCheckpoint(final).cards[id] == Record.Deleted)
}
