package com.mindtravel.reduction.runtime.tool.registry

import com.mindtravel.reduction.runtime.api.prompt.ModelText

import com.mindtravel.reduction.runtime.loading.tool.CapabilityMetadata
import com.mindtravel.reduction.runtime.loading.tool.CapabilityProvider
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.api.stringOrNull
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.json.JSONObject

/**
 * What tools answer, kept whole. An answer too long to hand over at once is cut into
 * pieces at the ends of lines; the assistant is given the first and told how many there
 * are, and fetches the others — by number, or the ones that hold given words — with
 * [ReadMoreTool]. Nothing a tool said is thrown away for being long.
 *
 * The answers of the latest [KEPT] long calls are held, for as long as the app runs.
 */
class LongResults {
    class Kept(val number: Int, val tool: String, val text: String, val pieces: List<String>)

    private val kept = ArrayList<Kept>()
    private var last = 0

    /**
     * What to hand the assistant for [text], the answer of [tool]: the text itself when it is
     * short, otherwise its first piece with a note of how to get the rest.
     */
    @Synchronized
    fun first(tool: String, text: String): String {
        if (text.length <= PIECE_CHARS) return text
        val entry = Kept(++last, tool, text, pieces(text))
        kept += entry
        while (kept.size > KEPT) kept.removeAt(0)
        return entry.pieces[0] + "\n\n" + note(entry, 1)
    }

    @Synchronized
    fun find(number: Int): Kept? = kept.firstOrNull { it.number == number }

    @Synchronized
    fun latest(): Kept? = kept.lastOrNull()

    /** The line under a piece: where it stands, and how the others are fetched. */
    fun note(entry: Kept, piece: Int): String = ModelText.text("tool/read_more/note",
        "number" to entry.number.toString(), "tool" to entry.tool,
        "length" to entry.text.length.toString(), "pieces" to entry.pieces.size.toString(),
        "piece" to piece.toString())

    companion object {
        /** How long a piece is at most. */
        const val PIECE_CHARS = 6_000
        const val KEPT = 12

        /** [text] in pieces of at most [PIECE_CHARS], each ending at the end of a line where it can. */
        fun pieces(text: String): List<String> {
            val made = ArrayList<String>()
            var from = 0
            while (from < text.length) {
                var to = minOf(text.length, from + PIECE_CHARS)
                if (to < text.length) {
                    // The last line break in the second half of the piece, so that pieces do not get very short.
                    val at = text.lastIndexOf('\n', to - 1)
                    if (at > from + PIECE_CHARS / 2) to = at + 1
                }
                made += text.substring(from, to)
                from = to
            }
            return made
        }
    }
}

/** Fetches the rest of a long answer: pieces by number, or the pieces that hold given words. */
class ReadMoreTool(private val results: LongResults) : ChatTool {

    override val metadata = CapabilityMetadata(provider = CapabilityProvider.HARNESS, keepsWholeResult = true)

    override val spec = ToolSpec(
        name = "read_more",
        description = ModelText.text("tool/read_more/description"),
        parameters = listOf(
            ToolParam("result", ModelText.text("tool/read_more/param/result"), required = false),
            ToolParam("piece", ModelText.text("tool/read_more/param/piece"), required = false),
            ToolParam("find", ModelText.text("tool/read_more/param/find"), required = false)
        )
    )

    override fun describe(argumentsJson: String): String {
        val args = JSONObject(argumentsJson)
        val find = args.stringOrNull("find")?.trim().orEmpty()
        return if (find.isNotEmpty()) ModelText.text("tool/read_more/describe/find", "find" to find.take(14))
        else ModelText.text("tool/read_more/describe/piece",
            "piece" to args.stringOrNull("piece")?.trim().orEmpty().ifEmpty { "2" })
    }

    override fun execute(argumentsJson: String): String {
        val args = JSONObject(argumentsJson)
        val asked = args.stringOrNull("result")?.trim().orEmpty()
        val entry = (if (asked.isEmpty()) results.latest() else asked.toIntOrNull()?.let(results::find))
            ?: return if (asked.isEmpty()) ModelText.text("tool/read_more/error/no_results")
            else ModelText.text("tool/read_more/error/no_such_result", "result" to asked)
        val count = entry.pieces.size

        val words = args.stringOrNull("find").orEmpty().split(Regex("[\\s,，、]+")).map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        val wanted: List<Int> = if (words.isNotEmpty()) {
            (1..count).filter { piece -> entry.pieces[piece - 1].lowercase().let { text -> words.all { it in text } } }
                .ifEmpty { return ModelText.text("tool/read_more/error/no_match",
                    "number" to entry.number.toString(), "count" to count.toString(),
                    "words" to words.joinToString(" ")) }
        } else {
            val range = RANGE.find(args.stringOrNull("piece").orEmpty()) ?: return ModelText.text(
                "tool/read_more/error/missing_selector",
                "number" to entry.number.toString(), "count" to count.toString())
            val from = range.groupValues[1].toInt()
            val to = range.groupValues[2].toIntOrNull() ?: from
            if (from !in 1..count) return ModelText.text("tool/read_more/error/piece_out_of_range",
                "number" to entry.number.toString(), "count" to count.toString(), "from" to from.toString())
            (from..minOf(to, count)).toList()
        }
        // As many as fit one answer; the rest are named, to be asked for next.
        val given = ArrayList<Int>()
        var room = AT_ONCE_CHARS
        for (piece in wanted) {
            val size = entry.pieces[piece - 1].length
            if (given.isNotEmpty() && size > room) break
            given += piece
            room -= size
        }
        return buildString {
            for (piece in given) {
                appendLine(ModelText.text("tool/read_more/piece_header",
                    "number" to entry.number.toString(), "piece" to piece.toString(), "count" to count.toString()))
                appendLine(entry.pieces[piece - 1].trimEnd('\n'))
            }
            val left = wanted - given.toSet()
            if (left.isNotEmpty()) appendLine(ModelText.text("tool/read_more/remaining",
                "pieces" to left.joinToString("、")))
            if (words.isNotEmpty()) appendLine(ModelText.text("tool/read_more/found",
                "words" to words.joinToString(" "), "pieces" to wanted.joinToString("、"), "count" to count.toString()))
        }.trimEnd()
    }

    private companion object {
        /** How much one call hands over: two pieces' worth. */
        const val AT_ONCE_CHARS = 2 * LongResults.PIECE_CHARS
        val RANGE = Regex("(\\d{1,4})(?:\\s*[-–~到至]\\s*(\\d{1,4}))?")
    }
}
