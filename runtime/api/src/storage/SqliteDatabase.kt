package com.mindtravel.reduction.runtime.api.storage

/** The five SQLite value classes. Parameter binding never infers a number from text. */
sealed interface SqlValue {
    data object Null : SqlValue
    data class Text(val value: String) : SqlValue
    data class Integer(val value: Long) : SqlValue
    data class Real(val value: Double) : SqlValue {
        init { require(value.isFinite()) { "SQLite REAL must be finite" } }
    }
    class Blob(bytes: ByteArray) : SqlValue {
        private val content = bytes.copyOf()
        fun bytes() = content.copyOf()
        override fun equals(other: Any?) = other is Blob && content.contentEquals(other.content)
        override fun hashCode() = content.contentHashCode()
        override fun toString() = "Blob(" + content.size + " bytes)"
    }
    companion object {
        fun of(value: Any?): SqlValue = when (value) {
            null -> Null
            is SqlValue -> value
            is String -> Text(value)
            is Boolean -> Integer(if (value) 1 else 0)
            is Byte -> Integer(value.toLong())
            is Short -> Integer(value.toLong())
            is Int -> Integer(value.toLong())
            is Long -> Integer(value)
            is Float -> Real(value.toDouble())
            is Double -> Real(value)
            is ByteArray -> Blob(value)
            else -> throw IllegalArgumentException("Unsupported SQL parameter type: " + value.javaClass.name)
        }
    }
}

/** A detached result row; SQL NULL stays distinct from empty text and zero. */
class SqlRow(names: List<String>, values: List<SqlValue>) {
    private val names = names.toList()
    private val values = values.toList()
    init { require(names.size == values.size) }
    val size get() = values.size
    fun columns(): List<String> = names.toList()
    fun value(index: Int): SqlValue = values[index]
    fun value(name: String): SqlValue {
        val found = names.withIndex().filter { it.value == name }
        require(found.size == 1) { "SQL column is missing or ambiguous: $name" }
        return value(found.single().index)
    }
    fun isNull(index: Int) = value(index) == SqlValue.Null
    fun text(index: Int) = (value(index) as? SqlValue.Text)?.value ?: throw IllegalStateException("SQL column $index is not TEXT")
    fun nullableText(index: Int) = if (isNull(index)) null else text(index)
    fun long(index: Int) = (value(index) as? SqlValue.Integer)?.value ?: throw IllegalStateException("SQL column $index is not INTEGER")
    fun real(index: Int) = (value(index) as? SqlValue.Real)?.value ?: throw IllegalStateException("SQL column $index is not REAL")
    fun blob(index: Int) = (value(index) as? SqlValue.Blob)?.bytes() ?: throw IllegalStateException("SQL column $index is not BLOB")
}

/** Sessions are scoped to one callback and thread. SQL templates belong to host code. */
interface SqlSession {
    fun execute(sql: String, parameters: List<SqlValue>)
    fun scan(sql: String, parameters: List<SqlValue>, visit: (SqlRow) -> Unit)
    fun execute(sql: String, vararg parameters: Any?) = execute(sql, parameters.map(SqlValue::of))
    fun query(sql: String, parameters: List<SqlValue>): List<SqlRow> = buildList { scan(sql, parameters) { add(it) } }
    fun query(sql: String, vararg parameters: Any?): List<SqlRow> = query(sql, parameters.map(SqlValue::of))
}

interface SqliteDatabase : AutoCloseable {
    /** Uses the current transaction if one exists; otherwise statements use SQLite autocommit. */
    fun <T> withSession(work: (SqlSession) -> T): T
    /** Nested calls use savepoints. A thrown failure rolls back that call, then propagates. */
    fun <T> transaction(work: (SqlSession) -> T): T
    /** Runs after the outer physical COMMIT. Rolled-back callbacks never run. */
    fun afterCommit(action: () -> Unit)
}

/** Native driver boundary. JDBC and Android implement only binding, rows and disposal. */
interface SqliteDriver : SqlSession, AutoCloseable

