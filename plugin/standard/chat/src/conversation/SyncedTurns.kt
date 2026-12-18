package com.mindtravel.reduction.plugin.standard.chat.conversation

/**
 * One conversation on two devices. The computer runs the main line; the phone is another
 * keyboard and speaker for it. While the phone cannot reach the computer it answers on its own
 * as a branch, and those replies carry [BRANCH] in their id so the computer can fold them back.
 *
 * This decides, from ids and order alone, what the main line does with lines that reached it
 * by sync. It needs no schema change: old messages and old devices read the same way.
 */
object SyncedTurns {
    /** A reply the phone gave on its own while the computer was out of reach. */
    const val BRANCH = "branch-"
    /** A branch reply that left work for the main line: it is woken on the question before it. */
    const val BRANCH_TODO = "branch-todo-"

    fun branchReply(id: String) = id.startsWith(BRANCH)

    class Line(val id: String, val user: Boolean, val at: Long, val settled: Boolean = false)

    /** [remember]: answered lines the main line only keeps as history. [answer]: questions it answers, in order. */
    data class Plan(val remember: List<String>, val answer: List<String>)

    /**
     * [known] were already here before this sync. Lines older than [window] are history the main
     * line has no use for now: a first sync after an upgrade must not replay a backlog.
     */
    fun plan(known: Set<String>, lines: List<Line>, now: Long, window: Long): Plan {
        fun fresh(line: Line) = line.id !in known && now - line.at <= window
        val remember = LinkedHashSet<String>()
        val answer = LinkedHashSet<String>()
        lines.forEachIndexed { index, line ->
            if (line.user || !branchReply(line.id) || !fresh(line)) return@forEachIndexed
            var start = index
            while (start > 0 && lines[start - 1].user) start--
            for (i in start..index) if (fresh(lines[i])) remember += lines[i].id
            if (line.id.startsWith(BRANCH_TODO)) lines.getOrNull(index - 1)?.takeIf { it.user }?.let { answer += it.id }
        }
        val lastReply = lines.indexOfLast { !it.user }
        for (line in lines.drop(lastReply + 1)) if (line.user && !line.settled && fresh(line)) answer += line.id
        return Plan(remember.toList(), answer.toList())
    }
}
