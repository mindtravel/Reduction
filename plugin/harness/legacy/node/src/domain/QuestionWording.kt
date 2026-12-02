package com.mindtravel.reduction.plugin.harness.legacy.node.domain

/** Only displayable prose crosses from a model result into a confirmation prompt. */
object QuestionWording {
    private val internalFormat=Regex("""[\r\n{}\[\]|`]|\*\*|://|\b[0-9a-fA-F]{8}-(?:[0-9a-fA-F]{4}-){3}[0-9a-fA-F]{12}\b|(?:order|workspace)/|执行回执|原工单|验收条件[：:]""")
    private fun sentence(value:String):String? = value.trim().takeIf { it.length in 2..68 && !internalFormat.containsMatchIn(it) }
    fun input(value:String):String? = sentence(value)?.takeIf { it.last() in "？?" && it.count { c->c in "？?" }==1 }
    fun approval(subject:String):String? = sentence(subject)?.takeIf { it.length<=36 && it.none { c->c in "。！？?!（）()" } && !Regex("尚未|没有|未完成|需补|未改").containsMatchIn(it) }
        ?.let { "「$it」可以算完成了吗？" }
}
