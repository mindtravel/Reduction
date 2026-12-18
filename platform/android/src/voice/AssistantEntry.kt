package com.mindtravel.reduction.platform.android.voice

/**
 * 系统把 Reduction 当作“数字助理”唤起时的入口。
 *
 * 耳机单击走 [com.mindtravel.reduction.platform.android.audio.MediaButtons]，但安卓只把这一下
 * 交给最近出过声的应用；听过音乐之后它就归音乐应用了。长按耳机、语音助手键、长按电源键或
 * 主页键则由系统发出下面这些意图，交给用户选定的默认助理，与谁最近出过声无关。
 *
 * 这里只认意图、不做别的：认出来就走与耳机单击完全相同的那一步
 * （[VoiceRuntime.onHeadsetGesture]），状态机里不多出新事件。
 */
object AssistantEntry {

    /** 默认助理被唤起（长按电源键、主页键或耳机助手键）。有处理它的界面，应用才会出现在默认助理的候选里。 */
    const val ACTION_ASSIST = "android.intent.action.ASSIST"

    /** 蓝牙耳机的语音助手手势（HFP 语音识别），屏幕亮着或熄着都会发。 */
    const val ACTION_VOICE_COMMAND = "android.intent.action.VOICE_COMMAND"

    /** 锁屏或熄屏时长按耳机的播放键，系统发这个。 */
    const val ACTION_VOICE_SEARCH_HANDS_FREE = "android.speech.action.VOICE_SEARCH_HANDS_FREE"

    val ACTIONS: Set<String> = setOf(ACTION_ASSIST, ACTION_VOICE_COMMAND, ACTION_VOICE_SEARCH_HANDS_FREE)

    fun isStart(action: String?): Boolean = action != null && action in ACTIONS

    /** 是发起对话的意图就交给 [gesture]（即耳机单击那一步），并返回 true；否则什么也不做。 */
    fun route(action: String?, gesture: () -> Unit): Boolean {
        if (!isStart(action)) return false
        gesture()
        return true
    }

    /**
     * 用户自己去选默认助理的系统页面，按顺序试：“助理和语音输入”、默认应用、系统设置首页。
     * 应用不替用户改这项设置，只把页面打开。
     */
    val SETTINGS_PAGES: List<String> = listOf(
        "android.settings.VOICE_INPUT_SETTINGS",
        "android.settings.MANAGE_DEFAULT_APPS_SETTINGS",
        "android.settings.SETTINGS"
    )
}
