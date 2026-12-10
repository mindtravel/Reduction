package com.mindtravel.reduction.plugin.standard.tasks.storage

import com.mindtravel.reduction.data.storage.library.MemoId
import com.mindtravel.reduction.data.storage.library.PersonalMemo
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.storage.library.PersonalTransaction
import com.mindtravel.reduction.runtime.api.workflow.MemoMaterialSource
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * The memo plugin: to-dos and their days, stored in the personal library. The
 * assistant writes here through its tool, the review card reads from here, and the
 * reminders are worked out from here. Nothing else keeps to-dos.
 *
 * A to-do is due on a day; it has no hour. It may also say which part of the day —
 * early morning, morning, afternoon, evening — and that is all the finer it gets. What the user said in relative terms —
 * "明天", "三天后" — is turned into a date when it is written, so a stored to-do means
 * the same thing however it is read later. A to-do may be written without a date; its
 * date is then empty.
 *
 * The reminder is one a day, in the morning, and it is about that day: what is due
 * today, and what was due earlier and is still open. To-dos with an empty date count as
 * tomorrow's, and are brought up with the question whether to fill their date in.
 *
 * A finished to-do leaves the reminders and stays in the record.
 */
class MemoStore(
    private val store: PersonalStore,
    private val now: () -> Long = System::currentTimeMillis,
    private val zone: ZoneId = ZoneId.systemDefault()
) : MemoMaterialSource {
    data class Memo(
        /** The number it is called by. It may change once, when two devices gave out the same number. */
        var id: Int,
        /** What to do, in the user's words. One line. */
        var text: String,
        /** The day it is due; null when the date is empty. */
        var due: LocalDate?,
        /** The part of the day it belongs to, when one was said; null means the day as a whole. No hour stands behind it. */
        var part: Part? = null,
        /** How it comes back; null for an ordinary to-do. It always has a date. */
        var repeat: Repeat? = null,
        var done: Boolean,
        val createdAt: Long,
        var doneAt: Long = 0,
        /** The last day the morning reminder brought it up, as yyyy-MM-dd; "" when never. */
        var remindedOn: String = "",
        /** Its name across devices; the number is only what it is called by on the card. */
        val uid: String = java.util.UUID.randomUUID().toString(),
        /** When what it says, its day, or whether it is done last changed. */
        var updatedAt: Long = createdAt
    )

    /** The parts of a day a to-do may belong to, in the order they come. */
    enum class Part(val label: String) {
        EARLY("早上"), MORNING("上午"), AFTERNOON("下午"), EVENING("晚上");

        companion object {
            fun of(said: String?): Part? = entries.firstOrNull { it.label == said?.trim() || it.name.equals(said?.trim(), ignoreCase = true) }
        }
    }

    @Volatile var onChange: () -> Unit = {}

    class SaveFailed(cause: Exception) : IllegalStateException("待办保存失败，请重试。", cause)

    private fun Memo.personal() = PersonalMemo(MemoId(uid), text, due?.toString(), part?.name, done, createdAt, doneAt, updatedAt, repeat?.name)

    private fun PersonalTransaction.number(uid: String): Int {
        val key = "memo.number." + uid
        meta(key)?.toInt()?.let { return it }
        val number = meta("memo.next")?.toInt() ?: 1
        setMeta(key, number.toString())
        setMeta("memo.next", (number + 1).toString())
        return number
    }

    private fun PersonalTransaction.rows() = memos().map { m ->
        Memo(number(m.id.value), m.text, m.due?.let(LocalDate::parse), Part.of(m.part), Repeat.of(m.repeat),
            m.done, m.createdAt, m.doneAt, meta("memo.reminder." + m.id.value).orEmpty(), m.id.value, m.updatedAt)
    }.sortedBy { it.id }

    private fun <T> change(work: PersonalTransaction.() -> T): T {
        val result = try { store.transaction(work) } catch (e: Exception) { throw SaveFailed(e) }
        runCatching { onChange() }
        return result
    }

    private fun write(memo: Memo): JSONObject = JSONObject().apply {
        put("id", memo.id)
        put("text", memo.text)
        put("due", memo.due?.toString() ?: JSONObject.NULL)
        put("part", memo.part?.name ?: JSONObject.NULL)
        put("repeat", memo.repeat?.name ?: JSONObject.NULL)
        put("done", memo.done)
        put("createdAt", memo.createdAt)
        put("doneAt", memo.doneAt)
        put("remindedOn", memo.remindedOn)
        put("uid", memo.uid)
        put("updatedAt", memo.updatedAt)
    }

    override fun materialOptions(): List<MemoMaterialSource.Option> = all().map { memo ->
        val label = listOfNotNull(memo.text, memo.due?.toString(), memo.part?.label, memo.repeat?.label,
            "已完成".takeIf { memo.done })
        MemoMaterialSource.Option(memo.uid, label.joinToString(" · "))
    }

    override fun snapshot(uid: String): JSONObject? = all().find { it.uid == uid }?.let(::write)
    fun all(): List<Memo> = store.transaction { rows() }
    fun open(): List<Memo> = all().filter { !it.done }
    fun find(id: Int): Memo? = all().find { it.id == id }

    fun add(text: String, due: LocalDate?, part: Part? = null, repeat: Repeat? = null): Memo = change {
        val uid = MemoId.new().value
        // A repeating to-do always has a date; adding one without a date starts today.
        val day = due ?: repeat?.let { DueParser.start(it, today()) }
        val memo = Memo(number(uid), oneLine(text), day, part, repeat, done = false, createdAt = now(), uid = uid)
        put(memo.personal())
        memo
    }

    fun update(id: Int, text: String? = null, due: LocalDate? = null, changeDue: Boolean = false,
               part: Part? = null, changePart: Boolean = false, repeat: Repeat? = null,
               changeRepeat: Boolean = false): Memo? = change {
        val memo = rows().find { it.id == id } ?: return@change null
        if (changePart) memo.part = part
        if (!text.isNullOrBlank()) memo.text = oneLine(text)
        if (changeDue && memo.due != due) {
            memo.due = due
            memo.remindedOn = ""
            setMeta("memo.reminder." + memo.uid, null)
        }
        if (changeRepeat) {
            memo.repeat = repeat
            if (repeat != null && memo.due == null) {
                memo.due = DueParser.start(repeat, today())
                memo.remindedOn = ""
                setMeta("memo.reminder." + memo.uid, null)
            }
        }
        if (memo.repeat != null && memo.due == null) memo.repeat = null
        memo.updatedAt = now()
        put(memo.personal())
        memo
    }

    fun setDone(id: Int, done: Boolean): Memo? = change {
        val memo = rows().find { it.id == id } ?: return@change null
        // Ticking a repeating to-do records today's occurrence and moves it on; it stays open.
        // There is no one-step-back here, so opening it again is left to the caller to refuse.
        if (memo.repeat != null) {
            if (done) {
                memo.due = DueParser.next(memo.repeat!!, memo.due ?: today(), today())
                memo.done = false
                memo.doneAt = now()
                memo.remindedOn = ""
                setMeta("memo.reminder." + memo.uid, null)
                memo.updatedAt = now()
                put(memo.personal())
            }
            return@change memo
        }
        if (memo.done != done) {
            memo.done = done
            memo.doneAt = if (done) now() else 0
            memo.updatedAt = now()
            if (!done) {
                memo.remindedOn = ""
                setMeta("memo.reminder." + memo.uid, null)
            }
            put(memo.personal())
        }
        memo
    }

    fun delete(id: Int): Boolean = change {
        val memo = rows().find { it.id == id } ?: return@change false
        deleteMemo(MemoId(memo.uid))
        true
    }

    fun markReminded(memos: List<Memo>) = store.transaction {
        for (memo in memos) setMeta("memo.reminder." + memo.uid, today().toString())
    }

    fun askAboutUndated(): List<Memo> = store.transaction {
        val day = today().toString()
        if (meta("memo.asked") == day) return@transaction emptyList()
        val undated = rows().filter { !it.done && it.due == null }
        setMeta("memo.asked", day.takeIf { undated.isNotEmpty() })
        undated
    }

    /**
     * What a day's reminder is about, worked out afresh from the open to-dos: those due
     * that day, those overdue, and those whose date is empty.
     */
    class Plan(val today: List<Memo>, val overdue: List<Memo>, val empty: List<Memo>) {
        val all: List<Memo> get() = overdue + today + empty
    }

    @Synchronized
    fun plan(): Plan {
        val day = today()
        val open = open()
        return Plan(
            today = open.filter { it.due == day },
            overdue = open.filter { it.due != null && it.due!! < day }.sortedBy { it.due },
            // An empty date counts as tomorrow, every day, until a date is filled in.
            empty = open.filter { it.due == null }
        )
    }

    /** What today's reminder still owes: the plan, less what has been brought up today already. */
    @Synchronized
    fun morningReminder(): List<Memo> {
        val day = today().toString()
        return plan().all.filter { it.remindedOn != day }
    }

    // ── the three blocks of the review card ─────────────────────────────────

    class View(
        val today: List<Memo>,
        val future: List<Memo>,
        val undated: List<Memo>
    )

    /**
     * The to-dos as the card shows them: those due today (overdue ones among them, as
     * they are today's work), those due later, and those without a date. In each block
     * the open ones come first, then by day; finished ones stay at the end, greyed.
     */
    @Synchronized
    fun view(): View {
        val day = today()
        fun listed(memos: List<Memo>): List<Memo> = memos
            .sortedWith(compareBy<Memo> { it.done }.thenBy { it.due ?: LocalDate.MAX }.thenBy { it.part?.ordinal ?: -1 })

        val items = all()
        return View(
            today = listed(items.filter { it.due != null && it.due!! <= day }),
            future = listed(items.filter { it.due != null && it.due!! > day }),
            undated = listed(items.filter { it.due == null })
        )
    }

    fun today(): LocalDate = Instant.ofEpochMilli(now()).atZone(zone).toLocalDate()

    /** Whether [memo] is open and its day has passed. */
    fun isOverdue(memo: Memo): Boolean = store.transaction {
        val current = memo(MemoId(memo.uid)) ?: return@transaction false
        !current.done && current.due?.let(LocalDate::parse)?.isBefore(today()) == true
    }

    private fun oneLine(text: String): String =
        text.trim().replace(Regex("\\s+"), " ").take(MAX_TEXT)

    companion object {
        const val MAX_TEXT = 200
    }
}
