# 语音模块

本模块负责语音供应商适配、回复文本提取与分句、语音合成缓存、朗读会话和播放诊断。平台负责实际麦克风、音频路由、播放资源和用户入口；共享音频契约位于 [runtime/api/src/audio](../../../runtime/api/src/audio)。

[GPT Realtime 接入需求与验收](../../../docs/plugin/standard/voice/gpt-realtime.md) 是本轮交给 DeepSeek 的待实现方案：Windows 首版显式开启，Realtime 直接负责语音对话，工具保留现有授权链，默认旧模式不变。当前文档和测试交接不表示已接通；生产接线与真实录音、听到回答的回执须另行完成。

现有入口包括 [SpeechController](src/SpeechController.kt)、[ReplyStreamer](src/ReplyStreamer.kt)、[DeepSeekAudioApi](src/model/DeepSeekAudioApi.kt) 和 [TtsSynthesizer](src/model/TtsSynthesizer.kt)。本模块已有单元测试任务为 `:plugin:standard:voice:test`；新增 Realtime 测试、冻结端口和运行命令见[契约测试交接](test/realtime/README.md)，缺生产实现时应保持真实 RED。
