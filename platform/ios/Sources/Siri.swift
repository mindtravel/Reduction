import AppIntents
import Foundation
#if DEBUG
import notify
#endif

struct ReductionShortcuts: AppShortcutsProvider {
    static var appShortcuts: [AppShortcut] {
        AppShortcut(intent: AskReduction(),
                    phrases: ["\(.applicationName) 听我说", "用 \(.applicationName) 语音对话",
                              "问一下 \(.applicationName)", "和 \(.applicationName) 对话", "问问 \(.applicationName)"],
                    shortTitle: "Reduction 听我说", systemImageName: "waveform")
        AppShortcut(intent: TodayInReduction(),
                    phrases: ["查看 \(.applicationName) 今天的计划", "查看 \(.applicationName) 的待办"],
                    shortTitle: "今天的计划", systemImageName: "checklist")
    }
}

struct AskReduction: AppIntent {
    static let title: LocalizedStringResource = "问一下 Reduction"
    static let description = IntentDescription("用 Siri 提问、记录待办或新建卡片。听写文字和对话上下文会发送给已配置的 DeepSeek 助手。")
    static let authenticationPolicy: IntentAuthenticationPolicy = .requiresLocalDeviceAuthentication
    @available(iOS 26.0, *)
    static var supportedModes: IntentModes { .background }

    @Parameter(title: "消息")
    var message: String?

    static var parameterSummary: some ParameterSummary {
        Summary("问一下 Reduction \(\.$message)")
    }

    @MainActor
    func perform() async throws -> some IntentResult & ProvidesDialog & ReturnsValue<String> {
        try await respond(in: .shared)
    }

    @MainActor
    func respond(in runtime: PhoneRuntime) async throws -> IntentResultContainer<String, Never, Never, IntentDialog> {
        let input: String
        if let message {
            input = message
        } else {
            #if DEBUG
            notify_post("com.mindtravel.reduction.ios.tests.siri.prompt")
            #endif
            input = try await $message.requestValue("Reduction 在听，你想让我做什么？")
        }
        let reply = try await runtime.core().askFromSiri(input)
        let spoken = try SiriReply.spoken(reply)
        #if DEBUG
        notify_post("com.mindtravel.reduction.ios.tests.siri.answered")
        #endif
        return .result(value: reply, dialog: "\(spoken)")
    }
}

struct TodayInReduction: AppIntent {
    static let title: LocalizedStringResource = "查看 Reduction 今天的计划"
    static let description = IntentDescription("在手机上查看今天和已过期的未完成待办。")
    static let authenticationPolicy: IntentAuthenticationPolicy = .requiresLocalDeviceAuthentication
    @available(iOS 26.0, *)
    static var supportedModes: IntentModes { .background }

    @MainActor
    func perform() async throws -> some IntentResult & ProvidesDialog & ReturnsValue<String> {
        try respond(in: .shared)
    }

    @MainActor
    func respond(in runtime: PhoneRuntime) throws -> IntentResultContainer<String, Never, Never, IntentDialog> {
        let memos = try runtime.core().store.state.memos
        let answer = SiriReply.plan(memos, today: MemoDays.name())
        return .result(value: answer, dialog: "\(answer)")
    }
}

enum SiriReply {
    static func plan(_ memos: [PhoneMemo], today: String) -> String {
        let pending = MemoDays.groups(memos, today: today).today.filter { !$0.done }
        guard !pending.isEmpty else { return "今天没有未完成的待办。" }
        let first = pending.prefix(3).map { memo in
            let time = MemoDays.label(memo, today: today)
            return "\(time)，\(memo.text.prefix(32))"
        }
        let remaining = pending.count > first.count ? "其余 \(pending.count - first.count) 件请在 Reduction 查看。" : ""
        return "截至今天有 \(pending.count) 件待办。\(first.joined(separator: "。"))。\(remaining)"
    }

    static func spoken(_ text: String) throws -> String {
        let parsed = try AttributedString(markdown: text, options: .init(interpretedSyntax: .inlineOnlyPreservingWhitespace))
        let plain = String(parsed.characters).replacing(#/(?m)^[ \t]*(?:#{1,6}|[-*>])[ \t]+/#, with: "")
            .split(whereSeparator: \.isWhitespace).joined(separator: " ")
        guard !plain.isEmpty else { return "请在 Reduction 查看完整回复。" }
        guard plain.count > 140 else { return plain }
        let prefix = plain.prefix(120)
        if let end = prefix.lastIndex(where: { "。！？!?".contains($0) }) {
            return String(prefix[...end]) + "完整回复请在 Reduction 查看。"
        }
        return String(prefix) + "……完整回复请在 Reduction 查看。"
    }
}

enum SiriIssue: Error, CustomLocalizedStringResourceConvertible {
    case empty, busy, missingKey, needsApp, timedOut, service, saved

    var localizedStringResource: LocalizedStringResource {
        switch self {
        case .empty: return "没有听到消息，请再说一次。"
        case .busy: return "Reduction 正在回答上一个问题，请稍后再试。"
        case .missingKey: return "请先在 Reduction 设置里配置 DeepSeek 助手。"
        case .needsApp: return "请打开 Reduction 修改已有资料或派发电脑任务。"
        case .timedOut: return "等待回复超时，请稍后再试。"
        case .service: return "没有收到完整回复，请在 Reduction 检查网络和助手设置。"
        case .saved: return "已有内容保存成功，但本轮没有全部完成。请在 Reduction 核对后再操作。"
        }
    }
}
