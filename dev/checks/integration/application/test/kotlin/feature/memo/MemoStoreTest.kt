package com.mindtravel.reduction.checks.application.feature.memo

import com.mindtravel.reduction.plugin.standard.tasks.MemoCard
import com.mindtravel.reduction.plugin.standard.tasks.MemoReminders
import com.mindtravel.reduction.plugin.standard.tasks.MemoView
import com.mindtravel.reduction.plugin.standard.tasks.tools.MemoTool
import com.mindtravel.reduction.runtime.api.events.NativeEvent

import com.mindtravel.reduction.runtime.api.events.EventSink
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.plugin.standard.tasks.storage.DueParser
import com.mindtravel.reduction.plugin.standard.tasks.storage.MemoStore
import com.mindtravel.reduction.plugin.standard.tasks.storage.Repeat
import com.mindtravel.reduction.data.storage.JdbcLedger
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import com.mindtravel.reduction.checks.application.testLibrary
import com.mindtravel.reduction.checks.application.blockPersonalWrites
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

class MemoStoreTest {

    @get:Rule
    val temporary = TemporaryFolder()

    private val zone = ZoneId.of("Asia/Shanghai")
    private val today = LocalDate.parse("2026-11-17") // a Tuesday

    private fun at(day: LocalDate, hour: Int = 12): Long =
        LocalDateTime.of(day.year, day.month, day.dayOfMonth, hour, 0).atZone(zone).toInstant().toEpochMilli()

    /** The clock the store under test reads; a test moves it to see another day. */
    private var clock = at(today)

    private fun store(file: File = File(temporary.newFolder(), "memos.json")) =
        MemoStore(testLibrary(file.parentFile), now = { clock }, zone = zone)

    private fun day(date: String): LocalDate = LocalDate.parse(date)

    private class Quiet : EventSink {
        override fun emit(event: NativeEvent) {}
    }

    private fun tool(store: MemoStore) = MemoTool(store, Quiet())

    // ── what was said becomes a day ─────────────────────────────────────────

    @Test
    fun everydayWordsAreReadAsDates() {
        assertEquals(day("2026-11-18"), DueParser.dayOf("2026-11-18", today))
        assertEquals(today, DueParser.dayOf("今天", today))
        assertEquals(today.plusDays(1), DueParser.dayOf("明天", today))
        assertEquals(today.plusDays(2), DueParser.dayOf("后天", today))
        assertEquals(today.plusDays(3), DueParser.dayOf("大后天", today))
        assertEquals(today.plusDays(5), DueParser.dayOf("5天后", today))
        assertEquals(today.plusDays(1), DueParser.dayOf("周三", today))
        assertEquals(today.plusDays(8), DueParser.dayOf("下周三", today))
        assertEquals(day("2026-11-18"), DueParser.dayOf("11-18", today))
        assertNull(DueParser.dayOf("改天吧", today))
        assertNull(DueParser.dayOf(null, today))
    }

    @Test
    fun aDayIsSaidWithoutAnHour() {
        assertEquals("今天", DueParser.describe(today, today))
        assertEquals("明天", DueParser.describe(today.plusDays(1), today))
        assertEquals("11-21", DueParser.describe(day("2026-11-21"), today))
        assertEquals("2027-01-03", DueParser.describe(day("2027-01-03"), today))
    }

    // ── the to-dos themselves ───────────────────────────────────────────────

    @Test
    fun aTodoKeepsItsDayAndSurvivesARestart() {
        val file = File(temporary.newFolder(), "memos.json")
        val made = store(file).add("交周报", day("2026-11-18"))
        val loaded = store(file).find(made.id)
        assertNotNull(loaded)
        assertEquals("交周报", loaded!!.text)
        assertEquals(day("2026-11-18"), loaded.due)
        assertEquals("2026-11-18", testLibrary(file.parentFile).memos().single().due)
    }

    @Test
    fun failedCompletionKeepsTheSavedTodoAndReturnsAFailedToolResult() {
        val file = File(temporary.newFolder(), "memos.json")
        val store = store(file)
        val original = store.add("交周报", today)
        val saved = testLibrary(file.parentFile).memos()
        var changes = 0
        store.onChange = { changes++ }
        val blocked = blockPersonalWrites(file.parentFile, "content_parts")
        val tool = tool(store)
        val args = """{"action":"done","id":"${original.id}"}"""

        val failed = tool.executeWithOutcome(args)
        assertFalse(store.find(original.id)!!.done)
        assertFalse(original.done)
        assertFalse(store(file).find(original.id)!!.done)
        assertEquals(saved, testLibrary(file.parentFile).memos())
        assertEquals(ToolExecution.Status.FAILED, failed.status)
        assertEquals("memo_save_failed", failed.errorCode)
        assertEquals(0, changes)

        blocked.close()
        assertEquals(ToolExecution.Status.SUCCEEDED, tool.executeWithOutcome(args).status)
        assertTrue(store(file).find(original.id)!!.done)
        assertEquals(1, changes)
    }

    @Test
    fun failedDeletionCanBeRetriedAfterRestart() {
        val file = File(temporary.newFolder(), "memos.json")
        val original = store(file).add("同步待办", today)
        blockPersonalWrites(file.parentFile, "content_parts", "DELETE").use {
            assertThrows(MemoStore.SaveFailed::class.java) { store(file).delete(original.id) }
        }
        val reopened = store(file)
        assertNotNull(reopened.find(original.id))
        assertTrue(reopened.delete(original.id))
        assertNull(store(file).find(original.id))
    }

    @Test
    fun numbersAreGivenOutOnceAndNeverAgain() {
        val store = store()
        val a = store.add("一", null)
        val b = store.add("二", null)
        store.delete(a.id)
        val c = store.add("三", null)
        assertEquals(listOf(1, 2, 3), listOf(a.id, b.id, c.id))
    }

    @Test
    fun theToolWritesOnlyADay() {
        val store = store()
        val tool = tool(store)
        // An hour, if the assistant sends one anyway, is not part of the protocol.
        val said = tool.execute("""{"action":"add","text":"下午三点开会","date":"2026-11-18","time":"15:00"}""")
        assertEquals("记下了 #1：下午三点开会，明天", said)
        assertEquals(day("2026-11-18"), store.find(1)!!.due)
        assertTrue(tool.spec.parameters.none { it.name == "time" })
        assertEquals("改好了 #1：下午三点开会，后天", tool.execute("""{"action":"update","id":"1","date":"后天"}"""))
    }

    @Test
    fun aPartOfTheDayIsKeptBesideTheDateAndNoHourStandsBehindIt() {
        val file = File(temporary.newFolder(), "memos.json")
        val store = store(file)
        val tool = tool(store)
        assertEquals("记下了 #1：交报告，明天 下午", tool.execute("""{"action":"add","text":"交报告","date":"2026-11-18","part":"下午"}"""))
        assertEquals("记下了 #2：买菜，明天", tool.execute("""{"action":"add","text":"买菜","date":"2026-11-18"}"""))
        assertEquals(MemoStore.Part.AFTERNOON, store.find(1)!!.part)
        assertNull(store.find(2)!!.part)
        val saved = testLibrary(file.parentFile).memos().single { it.text == "交报告" }
        assertEquals("2026-11-18", saved.due)
        assertEquals("AFTERNOON", saved.part)
        assertEquals(MemoStore.Part.AFTERNOON, store(file).find(1)!!.part)
        // It shows wherever the to-do does.
        assertTrue(MemoCard.render(store).contains("#1 交报告 · 明天 下午\n"))
        assertTrue(MemoCard.render(store).contains("#2 买菜 · 明天\n"))
        assertTrue(tool.execute("""{"action":"list"}""").contains("#1 交报告 · 明天 下午"))
        assertTrue(MemoView.json(store, MemoReminders.Capabilities(true, true)).contains("\"due\":\"明天 下午\""))
        assertFalse(Regex("\\d\\d:\\d\\d").containsMatchIn(MemoCard.render(store)))
        // Within a day, the whole-day ones first, then by part.
        tool.execute("""{"action":"add","text":"晨跑","date":"2026-11-18","part":"早上"}""")
        assertEquals(listOf("买菜", "晨跑", "交报告"), store.view().future.map { it.text })
        // Changed alone, taken away, and refused when it is not one of the four.
        assertEquals("改好了 #1：交报告，明天 晚上", tool.execute("""{"action":"update","id":"1","part":"晚上"}"""))
        assertEquals("改好了 #1：交报告，明天", tool.execute("""{"action":"update","id":"1","part":"none"}"""))
        assertTrue(tool.execute("""{"action":"update","id":"1","part":"半夜"}""").startsWith("没有生效"))
    }

    // ── the day's reminder ──────────────────────────────────────────────────

    @Test
    fun theReminderIsAboutTheDayItIsGivenOn() {
        val store = store()
        val todays = store.add("今天的", today)
        val tomorrows = store.add("明天的", today.plusDays(1))
        assertEquals(listOf(todays.id), store.morningReminder().map { it.id })
        // The next day it is tomorrow's turn, and yesterday's unfinished one comes along as overdue.
        clock = at(today.plusDays(1))
        assertEquals(listOf(todays.id, tomorrows.id), store.morningReminder().map { it.id })
        assertEquals(listOf(todays.id), store.plan().overdue.map { it.id })
    }

    @Test
    fun aTodoIsBroughtUpOnceADay() {
        val store = store()
        store.add("甲", today)
        store.add("乙", today.minusDays(2))
        val owed = store.morningReminder()
        assertEquals(2, owed.size)
        store.markReminded(owed)
        assertTrue(store.morningReminder().isEmpty())
        clock = at(today.plusDays(1))
        // Both are overdue now, and overdue is brought up every day.
        assertEquals(2, store.morningReminder().size)
    }

    @Test
    fun finishingTakesATodoOutOfTheRemindersAndTheRecordStays() {
        val store = store()
        val memo = store.add("回邮件", today)
        store.setDone(memo.id, true)
        assertTrue(store.morningReminder().isEmpty())
        assertTrue(store.find(memo.id)!!.done)
        store.setDone(memo.id, false)
        assertEquals(1, store.morningReminder().size)
    }

    @Test
    fun anOverdueTodoIsOverdueUntilFinishedOrMoved() {
        val store = store()
        val memo = store.add("交材料", today.minusDays(1))
        assertTrue(store.isOverdue(memo))
        store.markReminded(store.morningReminder())
        store.update(memo.id, due = today.plusDays(2), changeDue = true)
        assertFalse(store.isOverdue(memo))
        assertTrue(store.morningReminder().isEmpty())
        // On its new day it is reminded afresh.
        clock = at(today.plusDays(2))
        assertEquals(1, store.morningReminder().size)
    }

    // ── a date left empty ───────────────────────────────────────────────────

    @Test
    fun aTodoMayBeWrittenWithoutADateAndItsDateIsEmpty() {
        val store = store()
        val tool = tool(store)
        val unsaid = tool.execute("""{"action":"add","text":"换灯泡"}""")
        val named = tool.execute("""{"action":"add","text":"买花","date":"empty"}""")
        assertTrue(unsaid, unsaid.startsWith("记下了 #1"))
        assertTrue(named, named.startsWith("记下了 #2"))
        // What empty means stays in the program: the assistant only hears there is no time.
        assertFalse(unsaid.contains("empty") || unsaid.contains("明天"))
        assertFalse(tool.spec.description.contains("empty") || tool.spec.parameters.any { it.description.contains("empty") })
        assertNull(store.find(1)!!.due)
        assertNull(store.find(2)!!.due)
        assertFalse(MemoCard.render(store).contains("empty"))
        assertTrue(tool.execute("""{"action":"list"}""").contains("#2 买花 · 没有标记时间"))
        assertTrue(MemoView.json(store, reminders = null).contains("\"due\":\"empty\""))
    }

    @Test
    fun aDateThatCannotBeReadIsRefusedRatherThanTakenAsEmpty() {
        val store = store()
        val said = tool(store).execute("""{"action":"add","text":"换灯泡","date":"改天吧"}""")
        assertTrue(said, said.startsWith("没有生效"))
        assertTrue(store.all().isEmpty())
    }

    @Test
    fun anEmptyDateIsBroughtUpEveryMorningUntilItIsFilled() {
        val store = store()
        val memo = store.add("换灯泡", null)
        assertEquals(listOf(memo.id), store.plan().empty.map { it.id })
        store.markReminded(store.morningReminder())
        assertTrue(store.morningReminder().isEmpty())
        clock = at(today.plusDays(1))
        assertEquals(1, store.morningReminder().size)
        // A date ends it: the to-do waits for its own day.
        tool(store).execute("""{"action":"update","id":"${memo.id}","date":"2026-11-25"}""")
        assertTrue(store.plan().empty.isEmpty())
        assertTrue(store.morningReminder().isEmpty())
        // And taking the date away makes it empty again.
        tool(store).execute("""{"action":"update","id":"${memo.id}","date":"empty"}""")
        assertNull(store.find(memo.id)!!.due)
        assertEquals(1, store.morningReminder().size)
    }

    @Test
    fun undatedTodosArePutToTheUserInTalkOnceADay() {
        val store = store()
        store.add("想想假期去哪", null)
        store.add("有日期的", today.plusDays(3))
        val first = store.askAboutUndated()
        assertEquals(listOf("想想假期去哪"), first.map { it.text })
        assertTrue(store.askAboutUndated().isEmpty())
        clock = at(today.plusDays(1))
        assertEquals(1, store.askAboutUndated().size)
    }

    // ── the card's three blocks ─────────────────────────────────────────────

    @Test
    fun todayHoldsWhatIsLateAndWhatIsDueToday() {
        val store = store()
        val todays = store.add("今天的", today)
        val late = store.add("昨天的", today.minusDays(1))
        val tomorrow = store.add("明天的", today.plusDays(1))
        val undated = store.add("没日期的", null)
        val view = store.view()
        // Late first: what is overdue is the most urgent of today's work.
        assertEquals(listOf(late.id, todays.id), view.today.map { it.id })
        assertEquals(listOf(tomorrow.id), view.future.map { it.id })
        assertEquals(listOf(undated.id), view.undated.map { it.id })
    }

    @Test
    fun theCardSaysWhatIsDoneAndWhatIsLate() {
        val store = store()
        val done = store.add("做完了", today)
        store.setDone(done.id, true)
        store.add("还没做", today.plusDays(1))
        store.add("拖着的", today.minusDays(1))
        store.add("没日期", null)
        val text = MemoCard.render(store)
        assertTrue(text.contains("## 今天"))
        assertTrue(text.contains("## 未来"))
        assertTrue(text.contains("## 没日期"))
        assertTrue(text.contains("[x] #${done.id} 做完了 · 今天\n"))
        assertTrue(text.contains("还没做 · 明天\n"))
        assertTrue(text.contains("拖着的 · 11-16 · 已过期"))
        assertFalse(Regex("\\d\\d:\\d\\d").containsMatchIn(text))
    }

    @Test
    fun todaysFinishedWorkIsAllListed() {
        val store = store()
        repeat(12) { store.setDone(store.add("第 $it 件", today).id, true) }
        val text = MemoCard.render(store)
        assertTrue(text.contains("[x] #12 第 11 件"))
        assertTrue(text.contains("[x] #1 第 0 件"))
        assertFalse(text.contains("已完成 12 条"))
    }

    // ── repeating to-dos ────────────────────────────────────────────────────

    @Test
    fun theNextOccurrenceTableCoversMonthsYearsLeapDaysWorkdaysAndEarlyOrLateTicks() {
        data class Case(val rule: Repeat, val due: String, val today: String, val next: String)
        val cases = listOf(
            // Daily moves one day past today, whether ticked on time or late.
            Case(Repeat.DAILY, "2026-11-17", "2026-11-17", "2026-11-18"),
            Case(Repeat.DAILY, "2026-11-20", "2026-11-17", "2026-11-18"),
            // Workdays skip the weekend.
            Case(Repeat.WEEKDAYS, "2026-11-17", "2026-11-17", "2026-11-18"),
            Case(Repeat.WEEKDAYS, "2026-11-18", "2026-11-20", "2026-11-23"),
            Case(Repeat.WEEKDAYS, "2026-11-18", "2026-11-21", "2026-11-23"),
            Case(Repeat.WEEKDAYS, "2026-11-18", "2026-11-22", "2026-11-23"),
            // Weekly keeps its weekday and never returns today.
            Case(Repeat.WEEKLY, "2026-11-17", "2026-11-17", "2026-11-24"),
            Case(Repeat.WEEKLY, "2026-11-10", "2026-11-17", "2026-11-24"),
            Case(Repeat.WEEKLY, "2026-11-19", "2026-11-17", "2026-11-19"),
            // Monthly: the 31st uses the short month's last day, including a leap February.
            Case(Repeat.MONTHLY, "2026-01-31", "2026-01-31", "2026-02-28"),
            Case(Repeat.MONTHLY, "2026-01-31", "2026-02-15", "2026-02-28"),
            Case(Repeat.MONTHLY, "2026-01-31", "2026-02-28", "2026-03-31"),
            Case(Repeat.MONTHLY, "2024-01-31", "2024-02-01", "2024-02-29"),
            Case(Repeat.MONTHLY, "2026-03-31", "2026-04-01", "2026-04-30"),
            // Year end, and ticking early does not skip the next occurrence.
            Case(Repeat.MONTHLY, "2026-12-15", "2026-12-15", "2027-01-15"),
            Case(Repeat.MONTHLY, "2026-11-15", "2026-11-10", "2026-11-15")
        )
        for (case in cases) {
            assertEquals(case.toString(), day(case.next), DueParser.next(case.rule, day(case.due), day(case.today)))
        }
    }

    @Test
    fun aRuleWithoutADateStartsTodayOrOnTheNextWorkday() {
        assertEquals(today, DueParser.start(Repeat.DAILY, today))
        assertEquals(today, DueParser.start(Repeat.WEEKLY, today))
        assertEquals(today, DueParser.start(Repeat.MONTHLY, today))
        assertEquals(today, DueParser.start(Repeat.WEEKDAYS, today))
        assertEquals(day("2026-11-23"), DueParser.start(Repeat.WEEKDAYS, day("2026-11-21")))
        assertEquals(day("2026-11-23"), DueParser.start(Repeat.WEEKDAYS, day("2026-11-22")))

        val store = store()
        val memo = store.add("值日", null, repeat = Repeat.WEEKDAYS)
        assertEquals(today, memo.due)
        assertEquals(Repeat.WEEKDAYS, memo.repeat)
    }

    @Test
    fun edgeTr02Tr05ARepeatingTodoStartsAndTicksToItsNextOccurrence() {
        val store = store()
        val tool = tool(store)
        val said = tool.execute("""{"action":"add","text":"交周报","date":"2026-11-17","repeat":"每周"}""")
        assertEquals("记下了 #1：交周报，今天，每周", said)
        val first = store.find(1)!!
        assertEquals(Repeat.WEEKLY, first.repeat)
        assertEquals(today, first.due)
        assertTrue(MemoCard.render(store).contains("#1 交周报 · 今天 · 每周\n"))

        val ticked = tool.execute("""{"action":"done","id":"1"}""")
        assertEquals("完成了 #1：交周报，下一次 11-24", ticked)
        val next = store.find(1)!!
        assertEquals(1, next.id)
        assertFalse(next.done)
        assertTrue(next.doneAt > 0)
        assertEquals(day("2026-11-24"), next.due)
        assertEquals(Repeat.WEEKLY, next.repeat)
        // The plan card shows it again on its new date, labelled with the rule.
        assertTrue(MemoCard.render(store).contains("#1 交周报 · 11-24 · 每周\n"))
        assertTrue(MemoView.json(store, reminders = null).contains("\"repeat\":\"每周\""))
    }

    @Test
    fun edgeTr11AnOverdueRepeatAdvancesFromTodayNotFromTheMissedDay() {
        val store = store()
        val memo = store.add("倒垃圾", today.minusDays(5), repeat = Repeat.DAILY)
        assertTrue(store.isOverdue(memo))
        val ticked = store.setDone(memo.id, true)!!
        assertEquals(today.plusDays(1), ticked.due)
        assertFalse(ticked.done)
        assertFalse(store.isOverdue(ticked))
    }

    @Test
    fun edgeTr06RemovingTheRuleKeepsTheCurrentDateAsAnOrdinaryTodo() {
        val store = store()
        val tool = tool(store)
        tool.execute("""{"action":"add","text":"交电费","date":"2026-11-17","repeat":"每月"}""")
        store.setDone(1, true)
        assertEquals(day("2026-12-17"), store.find(1)!!.due)

        val said = tool.execute("""{"action":"update","id":"1","repeat":"none"}""")
        assertTrue(said, said.startsWith("改好了 #1"))
        val ordinary = store.find(1)!!
        assertNull(ordinary.repeat)
        assertEquals(day("2026-12-17"), ordinary.due)
        // It now behaves as an ordinary to-do: ticking closes it.
        store.setDone(1, true)
        assertTrue(store.find(1)!!.done)
    }

    @Test
    fun edgeTr10ReopeningARepeatingTodoIsRefusedAndKeepsItsDate() {
        val store = store()
        val tool = tool(store)
        tool.execute("""{"action":"add","text":"喂猫","date":"2026-11-17","repeat":"每天"}""")
        store.setDone(1, true)
        assertEquals(day("2026-11-18"), store.find(1)!!.due)

        val refused = tool.executeWithOutcome("""{"action":"done","id":"1","done":"false"}""")
        assertEquals(ToolExecution.Status.FAILED, refused.status)
        assertTrue(refused.text, refused.text.contains("周期待办"))
        assertEquals(day("2026-11-18"), store.find(1)!!.due)
        assertFalse(store.find(1)!!.done)
    }

    @Test
    fun edgeTr07DeletingARepeatingTodoRemovesTheWholeSeries() {
        val store = store()
        val tool = tool(store)
        tool.execute("""{"action":"add","text":"洗床单","date":"2026-11-17","repeat":"每周"}""")
        store.setDone(1, true)
        assertTrue(tool.execute("""{"action":"delete","id":"1"}""").startsWith("删掉了 #1"))
        assertTrue(store.all().isEmpty())
    }

    @Test
    fun edgeTr01Tr03Tr04Tr08Tr09OrdinaryTodosStillTickReopenAndDelete() {
        val store = store()
        val tool = tool(store)
        tool.execute("""{"action":"add","text":"交水费","date":"2026-11-17"}""")
        tool.execute("""{"action":"add","text":"丢垃圾","date":"2026-11-18"}""")
        val ordinary = store.find(1)!!
        assertNull(ordinary.repeat)

        tool.execute("""{"action":"done","id":"1"}""")
        assertTrue(store.find(1)!!.done)
        tool.execute("""{"action":"done","id":"1","done":"false"}""")
        assertFalse(store.find(1)!!.done)

        tool.execute("""{"action":"done","id":"2"}""")
        assertTrue(tool.execute("""{"action":"delete","id":"1"}""").startsWith("删掉了 #1"))
        assertTrue(tool.execute("""{"action":"delete","id":"2"}""").startsWith("删掉了 #2"))
        assertTrue(store.all().isEmpty())
    }

    @Test
    fun anOldMemoRowWithoutARuleReadsAsAnOrdinaryTodo() {
        val file = File(temporary.newFolder(), "memos.json")
        testLibrary(file.parentFile).snapshot()
        // A row written before the repeat rule existed has seven fields and no eighth.
        val old = JSONArray().put("换灯泡").put("2026-11-17").put(JSONObject.NULL).put(false)
            .put(0L).put(0L).put(0L)
        JdbcLedger(File(file.parentFile, "personal.sqlite3")).transaction { db ->
            db.execute("INSERT OR REPLACE INTO records(kind,id,deleted) VALUES('memo','legacy',0)")
            db.execute("INSERT OR REPLACE INTO content_parts(kind,id,part,body) VALUES('memo','legacy',0,?)", old.toString())
        }

        val store = store(file)
        val legacy = store.all().single()
        assertNull(legacy.repeat)
        assertEquals(day("2026-11-17"), legacy.due)
        // It keeps working as an ordinary to-do.
        store.setDone(legacy.id, true)
        assertTrue(store.find(legacy.id)!!.done)
    }
}
