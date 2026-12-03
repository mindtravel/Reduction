# 语音模块

本模块负责语音供应商适配、回复文本提取与分句、语音合成缓存、朗读会话和播放诊断。平台负责实际麦克风、音频路由、播放资源和用户入口；共享音频契约位于 [runtime/api/src/audio](../../../runtime/api/src/audio)。

[实时语音接入与验收](../../../docs/plugin/standard/voice/gpt-realtime.md) 使用按提供方和模型注册的会话接口。Windows 顶部选择器提供普通语音和已装配的实时模型。OpenAI 适配器实现独立的认证、协议与音频处理；宿主拥有采集租约、工具授权与历史保存。

普通语音入口包括 [SpeechController](src/SpeechController.kt)、[ReplyStreamer](src/ReplyStreamer.kt)、[DeepSeekAudioApi](src/model/DeepSeekAudioApi.kt) 和 [TtsSynthesizer](src/model/TtsSynthesizer.kt)。实时模型实现 [RealtimeVoiceSession](../../../runtime/api/src/audio/RealtimeVoice.kt)。模型路由和 OpenAI 协议测试均由 `:plugin:standard:voice:test` 执行。
