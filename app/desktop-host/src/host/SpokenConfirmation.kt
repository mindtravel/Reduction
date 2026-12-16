package com.mindtravel.reduction.app.desktophost.host

/**
 * A confirmation asked and answered in conversation instead of in a dialog. Only a short reply
 * that is plainly yes or no counts; anything else stays an ordinary message.
 */
internal object SpokenConfirmation {
    private val yes = setOf("好", "好的", "好吧", "可以", "行", "行吧", "发", "发吧", "发送", "确认", "确定", "同意", "是", "是的",
        "嗯", "嗯嗯", "对", "对的", "继续", "做吧", "去吧", "执行", "没问题", "可以的", "ok", "okay", "yes", "sure")
    private val no = setOf("不", "不要", "不行", "不可以", "别", "别发", "先别", "先别发", "取消", "等等", "等一下", "等下", "停", "停下",
        "算了", "不用", "不用了", "不发", "no", "stop", "cancel")
    private val filler = Regex("[\\s\\p{P}\\p{S}啊呀吧呢嘛哦噢]+")

    /** True to go ahead, false to stop, null when the reply is not an answer to the question. */
    fun decision(reply: String): Boolean? {
        val raw = reply.trim().lowercase()
        if (raw.isEmpty() || raw.length > 12) return null
        val exact = raw.replace(Regex("[\\s\\p{P}\\p{S}]+"), "")
        if (exact in no) return false
        if (exact in yes) return true
        val plain = raw.replace(filler, "")
        return when (plain) { in no -> false; in yes -> true; else -> null }
    }

    /** The one sentence the assistant says before a step that cannot be undone goes ahead. */
    fun question(request: McpApprovalRequest): String {
        val what = request.description.substringBefore('。').trim().ifEmpty { request.tool }
        val content = request.content.trim().takeIf(String::isNotEmpty)?.let { "，内容是「$it」" }.orEmpty()
        return "这一步做了就收不回来：$what$content。几秒后继续，说「等等」就停。"
    }

    /** Shown once when the assistant starts operating something the user asked it to operate. */
    fun notice(request: McpApprovalRequest): String =
        "开始操作：" + request.description.substringBefore('。').trim().ifEmpty { request.tool }
}
