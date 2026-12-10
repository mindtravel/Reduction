package com.mindtravel.reduction.plugin.standard.tasks.storage

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.YearMonth
import java.time.format.DateTimeFormatter

/** The four ways a to-do can come back. There are no intervals, end dates, or exceptions. */
enum class Repeat(val label: String) {
    DAILY("每天"), WEEKDAYS("工作日"), WEEKLY("每周"), MONTHLY("每月");

    companion object {
        fun of(said: String?): Repeat? = entries.firstOrNull {
            it.label == said?.trim() || it.name.equals(said?.trim(), ignoreCase = true)
        }
    }
}

/**
 * Turns what was said about when into a day, once, at the moment the to-do is written.
 * Afterwards the to-do carries a date, not a phrase: "明天" means the same thing the day
 * after as it did the day it was heard. A to-do is due on a day; it has no hour.
 *
 * Dates come as yyyy-MM-dd — the assistant is asked to work relative words like "后天"
 * out from the today it is given — or, as a fallback, in a few everyday forms.
 */
object DueParser {

    /** What a date is called when it was left unfilled. */
    const val EMPTY = "empty"

    private val FULL_FORMS = listOf(
        DateTimeFormatter.ofPattern("yyyy-M-d"),
        DateTimeFormatter.ofPattern("yyyy/M/d")
    )

    /** A month and a day without a year: 11-18, 11/18. */
    private val MONTH_DAY = Regex("^(\\d{1,2})[-/](\\d{1,2})$")

    /** [raw] as yyyy-MM-dd or one of the everyday forms; null when it cannot be read. */
    fun dayOf(raw: String?, today: LocalDate): LocalDate? {
        val text = raw?.trim()
        if (text.isNullOrEmpty()) return null
        for (form in FULL_FORMS) {
            runCatching { return LocalDate.parse(text, form) }
        }
        // A day without a year is the next time that day comes round: this year, or the next.
        MONTH_DAY.find(text)?.let { match ->
            val month = match.groupValues[1].toIntOrNull() ?: return null
            val day = match.groupValues[2].toIntOrNull() ?: return null
            runCatching { LocalDate.of(today.year, month, day) }.onSuccess { date ->
                return if (date.isBefore(today)) date.plusYears(1) else date
            }
        }
        when (text) {
            "今天", "今日" -> return today
            "明天", "明日" -> return today.plusDays(1)
            "后天" -> return today.plusDays(2)
            "大后天" -> return today.plusDays(3)
        }
        Regex("^(\\d{1,3})\\s*天(?:以)?后$").find(text)?.groupValues?.get(1)?.toLongOrNull()?.let {
            return today.plusDays(it)
        }
        val weekday = Regex("^(下|这|本)?(?:周|星期|礼拜)([一二三四五六日天])$").find(text)
        if (weekday != null) {
            val target = "一二三四五六日".indexOf(weekday.groupValues[2].replace("天", "日")) + 1
            if (target == 0) return null
            var ahead = (target - today.dayOfWeek.value + 7) % 7
            // "周三" said on a Wednesday is today; "下周三" never is.
            if (weekday.groupValues[1] == "下") {
                if (ahead == 0) ahead = 7 else ahead += 7
            }
            return today.plusDays(ahead.toLong())
        }
        return null
    }

    /**
     * The first occurrence of a [rule] added without a date: today, or the next workday for
     * workdays when today is a weekend.
     */
    fun start(rule: Repeat, today: LocalDate): LocalDate = when (rule) {
        Repeat.WEEKDAYS -> workdayFrom(today, includeToday = true)
        else -> today
    }

    /**
     * The next occurrence of [rule] strictly after [today]. It never returns a past date and
     * advances from [today], not from a missed [due] day. [due] keeps the weekly weekday and
     * the monthly day of month; monthly uses the last day of a short month.
     */
    fun next(rule: Repeat, due: LocalDate, today: LocalDate): LocalDate = when (rule) {
        Repeat.DAILY -> today.plusDays(1)
        Repeat.WEEKDAYS -> workdayFrom(today, includeToday = false)
        Repeat.WEEKLY -> {
            var ahead = (due.dayOfWeek.value - today.dayOfWeek.value + 7) % 7
            if (ahead == 0) ahead = 7
            today.plusDays(ahead.toLong())
        }
        Repeat.MONTHLY -> monthlyAfter(due.dayOfMonth, today)
    }

    private fun workdayFrom(from: LocalDate, includeToday: Boolean): LocalDate {
        var day = if (includeToday) from else from.plusDays(1)
        while (day.dayOfWeek == DayOfWeek.SATURDAY || day.dayOfWeek == DayOfWeek.SUNDAY) day = day.plusDays(1)
        return day
    }

    private fun monthlyAfter(dayOfMonth: Int, today: LocalDate): LocalDate {
        fun inMonth(month: YearMonth) = month.atDay(minOf(dayOfMonth, month.lengthOfMonth()))
        val thisMonth = inMonth(YearMonth.from(today))
        return if (thisMonth.isAfter(today)) thisMonth else inMonth(YearMonth.from(today).plusMonths(1))
    }

    /** A day and, when there is one, the part of it: 明天 下午, 11-18. */
    fun describe(day: LocalDate, part: MemoStore.Part?, today: LocalDate): String =
        describe(day, today) + (part?.let { " " + it.label } ?: "")

    /** A day as the card and the reminder say it: 今天, 明天, 11-18, 2027-01-03. */
    fun describe(day: LocalDate, today: LocalDate): String = when (day) {
        today -> "今天"
        today.plusDays(1) -> "明天"
        today.plusDays(2) -> "后天"
        else -> if (day.year == today.year) {
            "%02d-%02d".format(day.monthValue, day.dayOfMonth)
        } else {
            "%04d-%02d-%02d".format(day.year, day.monthValue, day.dayOfMonth)
        }
    }
}
