package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.data.storage.sqlite.JdbcSqliteDatabase
import com.mindtravel.reduction.plugin.harness.shared.SessionSchema
import com.mindtravel.reduction.runtime.api.storage.SqlSession
import com.mindtravel.reduction.runtime.api.storage.SqlValue
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.sql.Connection
import java.sql.DriverManager

/**
 * Opens an older data directory and copies the two former app databases into the one session
 * store. The originals stay in place and are backed up before the first copy. A marker per
 * source makes a repeated open a no-op, and a failed copy never deletes the original file.
 */
object LegacySessionMigration {
    private val names = setOf("conversation-delivery.sqlite3", "assistant-questions.sqlite3")

    fun migrate(data: File): Int {
        val target = SessionStore.file(data)
        val sources = discover(data, target)
        SessionStore.install(target)
        if (sources.isEmpty()) return 0
        var migrated = 0
        JdbcSqliteDatabase(target).use { database ->
            for (source in sources) if (migrateSource(database, source)) migrated++
        }
        return migrated
    }

    private fun discover(data: File, target: File): List<File> {
        val root = File(data, "native-runtime")
        if (!root.isDirectory) return emptyList()
        val canonicalTarget = target.canonicalFile
        return root.walkTopDown()
            .filter { it.isFile && it.name in names && it.canonicalFile != canonicalTarget }
            .sortedBy { it.absolutePath }
            .toList()
    }

    private fun migrateSource(database: JdbcSqliteDatabase, source: File): Boolean {
        val key = source.canonicalPath
        val kind = detect(source) ?: return false
        if (alreadyMigrated(database, key)) return false
        backup(source)
        val size = source.length()
        val digest = digest(source)
        return DriverManager.getConnection("jdbc:sqlite:" + source.toURI().toASCIIString() + "?mode=ro").use { connection ->
            database.transaction { sql ->
                if (alreadyMigrated(sql, key)) return@transaction false
                when (kind) {
                    Kind.DELIVERY -> {
                        requireLegacyVersion(connection, "conversation_delivery_schema", "conversation-delivery")
                        copySchemaRows(connection, sql)
                        listOf("conversation_route", "conversation_message", "conversation_offer",
                            "conversation_receipt", "conversation_clear", "conversation_confirmation")
                            .forEach { copy(connection, sql, it) }
                    }
                    Kind.QUESTIONS -> listOf("super_question", "user_answer", "answer_delivery", "question_archive")
                        .forEach { copy(connection, sql, it) }
                }
                sql.execute("INSERT OR REPLACE INTO ${SessionSchema.MIGRATION_TABLE}(source, size, sha256, at) VALUES(?,?,?,?)",
                    key, SqlValue.Integer(size), SqlValue.Text(digest), SqlValue.Integer(System.currentTimeMillis()))
                true
            }
        }
    }

    private enum class Kind { DELIVERY, QUESTIONS }

    private fun detect(source: File): Kind? {
        val tables = runCatching {
            DriverManager.getConnection("jdbc:sqlite:" + source.toURI().toASCIIString() + "?mode=ro").use { connection ->
                connection.createStatement().use { statement ->
                    statement.executeQuery("SELECT name FROM sqlite_master WHERE type='table'").use { rows ->
                        buildSet { while (rows.next()) add(rows.getString(1)) }
                    }
                }
            }
        }.getOrNull() ?: return null
        return when {
            tables.any { it.startsWith("conversation_") } -> Kind.DELIVERY
            "super_question" in tables || "user_answer" in tables || "answer_delivery" in tables || "question_archive" in tables -> Kind.QUESTIONS
            else -> null
        }
    }

    private fun alreadyMigrated(database: JdbcSqliteDatabase, source: String): Boolean =
        database.withSession { sql ->
            sql.query("SELECT 1 FROM ${SessionSchema.MIGRATION_TABLE} WHERE source=?", source).isNotEmpty()
        }

    private fun alreadyMigrated(sql: SqlSession, source: String): Boolean =
        sql.query("SELECT 1 FROM ${SessionSchema.MIGRATION_TABLE} WHERE source=?", source).isNotEmpty()

    private fun backup(source: File) {
        val backup = File(source.parentFile, source.name + ".pre-session-log.bak")
        if (!backup.exists()) Files.copy(source.toPath(), backup.toPath(), StandardCopyOption.COPY_ATTRIBUTES)
    }

    private fun digest(source: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        source.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun requireLegacyVersion(connection: Connection, table: String, label: String) {
        val exists = connection.createStatement().use { statement ->
            statement.executeQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='$table'").use { it.next() }
        }
        if (!exists) return
        val versions = connection.createStatement().use { statement ->
            statement.executeQuery("SELECT version FROM $table").use { rows ->
                buildList { while (rows.next()) add(rows.getLong(1)) }
            }
        }
        if (versions.any { it > SessionSchema.CURRENT_VERSION })
            throw SessionSchema.UnsupportedVersion(
                "Legacy $label schema version ${versions.maxOrNull()} is newer than supported version ${SessionSchema.CURRENT_VERSION}")
    }

    private fun copySchemaRows(connection: Connection, target: SqlSession) {
        val exists = connection.createStatement().use { statement ->
            statement.executeQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='conversation_delivery_schema'").use { it.next() }
        }
        if (!exists) return
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT version, scope FROM conversation_delivery_schema").use { rows ->
                while (rows.next()) {
                    val version = rows.getLong(1)
                    val scope = rows.getString(2)
                    if (target.query("SELECT 1 FROM conversation_delivery_schema WHERE version=? AND scope=?",
                            version, scope).isEmpty())
                        target.execute("INSERT INTO conversation_delivery_schema(version, scope) VALUES(?,?)", version, scope)
                }
            }
        }
    }

    private fun copy(connection: Connection, target: SqlSession, table: String) {
        val sourceColumns = connection.createStatement().use { statement ->
            statement.executeQuery("PRAGMA table_info($table)").use { rows ->
                buildList { while (rows.next()) add(rows.getString(2)) }
            }
        }
        if (sourceColumns.isEmpty()) return
        val targetColumns = target.query("PRAGMA table_info($table)").map { it.text(1) }.toSet()
        val columns = sourceColumns.filter { it in targetColumns }
        if (columns.isEmpty()) return
        val list = columns.joinToString(",")
        connection.prepareStatement("SELECT $list FROM $table").use { select ->
            select.executeQuery().use { rows ->
                while (rows.next()) {
                    val parameters = columns.indices.map { index -> SqlValue.of(rows.getObject(index + 1)) }
                    target.execute("INSERT OR REPLACE INTO $table($list) VALUES(${columns.joinToString(",") { "?" }})", parameters)
                }
            }
        }
    }
}
