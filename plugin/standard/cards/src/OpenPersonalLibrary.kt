package com.mindtravel.reduction.plugin.standard.cards

import com.mindtravel.reduction.runtime.api.storage.LedgerConnection
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.plugin.standard.cards.format.CardDocument
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/** The one personal database file name every host opens; stored identifiers depend on it. */
const val PERSONAL_LIBRARY_FILE = "personal.sqlite3"

/**
 * Old personal-data files whose presence forbids creating an empty library. Automatic cleanup in
 * the desktop host must never move them: see DataDirectoryManifest's protected entries.
 */
val LEGACY_PERSONAL_MARKERS = listOf(
    "cards", "memos.json", "chat_history.json", "chat_history.json.cleared", "appearance.json", "backup-before-personal",
)

/** Open only the current database. Older files are evidence for an explicit offline conversion. */
fun openPersonalLibrary(directory: File, openConnection: () -> LedgerConnection): PersonalStore {
    val database = File(directory, PERSONAL_LIBRARY_FILE).toPath()
    require(!Files.isSymbolicLink(database)) { "个人库路径不能是符号链接" }
    val existing = Files.exists(database, NOFOLLOW_LINKS) && Files.isRegularFile(database, NOFOLLOW_LINKS) && Files.size(database) > 0
    val old = LEGACY_PERSONAL_MARKERS
        .filter { Files.exists(File(directory, it).toPath(), NOFOLLOW_LINKS) }
    check(existing || old.isEmpty()) { "发现旧个人资料，须先离线转换；未创建空库：" + old.joinToString("、") }
    val store = PersonalStore(openConnection())
    store.transaction {
        // A previous failed import can leave a valid but empty database beside untouched source files.
        check(old.isEmpty() || meta("library.imported") == "1" || meta("library.runtime.schema") == PersonalStore.CURRENT_SCHEMA_VERSION.toString()) {
            "旧个人资料没有完整转换回执，未启用当前数据库"
        }
        if (meta(CARD_FORMAT_META) != CARD_FORMAT_VERSION) {
            val failures = mutableListOf<String>()
            for (card in cards()) {
                runCatching { CardDocument.canonicalStored(card.document) }
                    .onSuccess { next ->
                        if (next != card.document)
                            put(card.copy(document = next, updatedAt = maxOf(System.currentTimeMillis(), card.updatedAt + 1)))
                    }
                    .onFailure { failures += card.path + "：" + (it.message ?: it.javaClass.simpleName) }
            }
            if (failures.isEmpty()) setMeta(CARD_FORMAT_META, CARD_FORMAT_VERSION)
            else System.err.println("CARD 格式迁移仍有 " + failures.size + " 张卡失败：" + failures.take(5).joinToString("；"))
        }
        setMeta("library.runtime.schema", PersonalStore.CURRENT_SCHEMA_VERSION.toString())
    }
    return store
}

private const val CARD_FORMAT_META = "cards.format.version"
private const val CARD_FORMAT_VERSION = "3"
