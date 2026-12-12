package com.mindtravel.reduction.plugin.harness.superagent.runtime.infra

import com.ibm.icu.text.BreakIterator
import java.util.Locale

/** Same ICU data and word-like segment classes as the pinned Node Intl.Segmenter oracle. */
object TextLimits {
    const val IM_WORDS=100
    const val NOTE_WORDS=30
    private val words=ThreadLocal.withInitial { BreakIterator.getWordInstance(Locale.CHINESE) }
    fun wordCount(text:String):Int {
        val iterator=words.get()
        iterator.setText(text);iterator.first()
        var count=0
        while(iterator.next()!=BreakIterator.DONE)if(iterator.ruleStatus>=BreakIterator.WORD_NONE_LIMIT)count++
        return count
    }
    fun checkedImText(text:String):String {
        val count=wordCount(text)
        require(count<=IM_WORDS) {
            "IM message has "+count+" words; maximum is "+IM_WORDS+". Rewrite as a short high-level update. Do not split it into multiple messages."
        }
        return text
    }
}
