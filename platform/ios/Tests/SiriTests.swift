import AppIntents
import Foundation
import XCTest
@testable import Reduction

final class SiriTests: XCTestCase {
    private var root: URL { URL.cachesDirectory.appending(path: "ReductionSiriTests") }
    private var directory: URL { root.appending(path: "Library") }

    override func tearDownWithError() throws {
        if FileManager.default.fileExists(atPath: root.path) { try FileManager.default.removeItem(at: root) }
    }

    @MainActor
    private func runtime() -> PhoneRuntime {
        PhoneRuntime(directory: directory, cache: root.appending(path: "Cache"))
    }

    @MainActor
    func testOfflinePlanAndEmptyQuestion() async throws {
        let runtime = runtime()
        XCTAssertNil(runtime.page)
        XCTAssertEqual(AskReduction.authenticationPolicy, .requiresLocalDeviceAuthentication)
        XCTAssertEqual(TodayInReduction.authenticationPolicy, .requiresLocalDeviceAuthentication)
        if #available(iOS 26, *) {
            XCTAssertEqual(AskReduction.supportedModes, .background)
            XCTAssertEqual(TodayInReduction.supportedModes, .background)
            XCTAssertTrue(OpenReduction.supportedModes.contains(.foreground(.immediate)))
        }
        let plan = TodayInReduction()
        XCTAssertEqual(try plan.respond(in: runtime).value, "今天没有未完成的待办。")
        let core = try runtime.core()
        let store = core.store
        let now = MemoDays.name()
        _ = try store.applyMemo(["action":"add", "text":"验证 Siri 追问", "date":"今天", "part":"下午"], allowEditing: false)
        _ = try store.applyMemo(["action":"add", "text":"确认旧版数据", "date":"昨天"], allowEditing: false)
        _ = try store.applyMemo(["action":"add", "text":"检查跨日显示", "date":"明天"], allowEditing: false)
        _ = try store.applyMemo(["action":"add", "text":"备份手机资料", "date":"今天"], allowEditing: false)
        try store.memoDone(try XCTUnwrap(store.state.memos.last?.id), done: true)
        let before = try PhoneStore(directory: directory).state
        let answer = try plan.respond(in: runtime)
        XCTAssertNotNil(answer.dialog)
        let text = try XCTUnwrap(answer.value)
        XCTAssertTrue(text.contains("今天 下午，验证 Siri 追问"))
        XCTAssertTrue(text.contains("昨天，确认旧版数据"))
        XCTAssertFalse(text.contains("检查跨日显示"))
        XCTAssertFalse(text.contains("备份手机资料"))
        XCTAssertEqual(try PhoneStore(directory: directory).state, before)
        XCTAssertEqual(before.memos[2].due, RelativeDates.dayOf("明天", referenceDate: now))
        XCTAssertTrue(try runtime.core() === core)
        print("REDUCTION_SIRI_TRACE SIR1 Replied")

        let ask = AskReduction()
        ask.message = "  \n "
        do {
            _ = try await ask.respond(in: runtime)
            XCTFail("空消息未被拒绝")
        } catch SiriIssue.empty {
            XCTAssertEqual(try PhoneStore(directory: directory).state, before)
            print("REDUCTION_SIRI_TRACE SIR2 Stopped")
        }
        if try store.assistantKey().isEmpty {
            ask.message = "今天是星期几？"
            do {
                _ = try await ask.respond(in: runtime)
                XCTFail("未配置助手时不应发出问题")
            } catch SiriIssue.missingKey {
                XCTAssertEqual(try PhoneStore(directory: directory).state, before)
            }
        }
        XCTAssertNil(runtime.page)
    }

    @MainActor
    func testBackgroundWriteLimits() throws {
        let store = try runtime().core().store
        _ = try store.applyMemo(["action":"add", "text":"核对 Siri 语音入口", "date":"下周二"], allowEditing: false)
        _ = try store.applyCards("*** Add Card: Siri\nPurpose: 使用方法\n+问一下 Reduction", allowEditing: false)
        let before = store.state
        let id = try XCTUnwrap(before.memos.first?.id)
        for action in ["update", "delete", "done"] {
            XCTAssertThrowsError(try store.applyMemo(["action":.string(action), "id":.number(Double(id)),
                                                      "text":"编辑口令"], allowEditing: false)) { error in
                XCTAssertEqual(error as? SiriIssue, .needsApp)
            }
        }
        let mixed = "*** Add Card: 快捷指令\nPurpose: 使用方法\n+今天的计划\n*** Delete Card: Siri"
        XCTAssertThrowsError(try store.applyCards(mixed, allowEditing: false)) { error in
            XCTAssertEqual(error as? SiriIssue, .needsApp)
        }
        XCTAssertEqual(try PhoneStore(directory: directory).state, before)
        let settings: JSON = ["opencodeEnabled":true, "opencodeWriteEnabled":true]
        func names(siri: Bool) -> Set<String> {
            Set(PhoneTools.available(settings: settings, online: true, fromSiri: siri).map { $0["function"]["name"].text })
        }
        XCTAssertEqual(names(siri: false).subtracting(names(siri: true)), ["run_agent", "session_status"])
        XCTAssertTrue(names(siri: true).isSuperset(of: ["todo", "read_card", "patch_cards"]))
        _ = try store.applyMemo(["action":"done", "id":.number(Double(id))])
        XCTAssertTrue(try XCTUnwrap(store.state.memos.first).done)
    }

    func testSpokenSummary() throws {
        XCTAssertEqual(try SiriReply.spoken("**明天**\n查看[计划](https://www.apple.com/)。"), "明天 查看计划。")
        XCTAssertEqual(try SiriReply.spoken("## 计划\n- 今天\n- 明天"), "计划 今天 明天")
        let long = String(repeating: "今天的计划已更新。", count: 25)
        let summary = try SiriReply.spoken(long)
        XCTAssertLessThanOrEqual(summary.count, 140)
        XCTAssertTrue(summary.hasSuffix("。完整回复请在 Reduction 查看。"))
    }

    @MainActor
    func testCancelAndBusyWithConfiguredAssistant() async throws {
        let core = try runtime().core()
        guard try !core.store.assistantKey().isEmpty else { throw XCTSkip("设备未配置对话助手") }
        let task = try core.startSiriTurn("今天是星期几？")
        defer { task.cancel() }
        XCTAssertThrowsError(try core.startSiriTurn("明天是星期几？")) { error in
            XCTAssertEqual(error as? SiriIssue, .busy)
        }
        XCTAssertThrowsError(try core.submit(id: UUID().uuidString, raw: "查看今天的计划"))
        let state = try PhoneStore(directory: directory).state
        XCTAssertEqual(state.history.map(\.role), ["user"])
        XCTAssertEqual(state.history[0].referenceDate, MemoDays.name())
        print("REDUCTION_SIRI_TRACE SIR6 Stopped")
        task.cancel()
        do {
            _ = try await task.value
            XCTFail("已取消的请求仍然完成")
        } catch is CancellationError {
            XCTAssertEqual(try PhoneStore(directory: directory).state, state)
            let next = try core.startSiriTurn("明天是几号？")
            next.cancel()
            do { _ = try await next.value; XCTFail("第二次取消未生效") } catch is CancellationError {}
            XCTAssertEqual(try PhoneStore(directory: directory).state.history.map(\.role), ["user", "user"])
            print("REDUCTION_SIRI_TRACE SIR3 Asking SIR5 Stopped")
        }
    }

    @MainActor
    func testLiveRelativeDateWithConfiguredAssistant() async throws {
        let runtime = runtime()
        let core = try runtime.core()
        guard try !core.store.assistantKey().isEmpty else { throw XCTSkip("设备未配置对话助手") }
        let request = AskReduction()
        request.message = "明天和下周二分别是几号？只按顺序回答两个 yyyy-MM-dd 格式的日期，无需创建待办。"
        let result = try await request.respond(in: runtime)
        let answer = try XCTUnwrap(result.value)
        XCTAssertNotNil(result.dialog)
        let state = try PhoneStore(directory: directory).state
        XCTAssertEqual(state.history.map(\.role), ["user", "assistant"])
        let question = try XCTUnwrap(state.history.first)
        let reply = try XCTUnwrap(state.history.last)
        XCTAssertNotEqual(question.id, reply.id)
        XCTAssertEqual(question.content, request.message)
        let day = try XCTUnwrap(question.referenceDate)
        XCTAssertEqual(reply.referenceDate, day)
        for phrase in ["明天", "下周二"] {
            let expected = try XCTUnwrap(RelativeDates.dayOf(phrase, referenceDate: day))
            XCTAssertTrue(question.modelContent.contains(expected))
            XCTAssertTrue(answer.contains(expected))
        }
        XCTAssertEqual(reply.content, answer)
        XCTAssertTrue(state.memos.isEmpty && state.cards.isEmpty)
        XCTAssertNil(runtime.page)
        print("REDUCTION_SIRI_TRACE SIR3 Asking SIR4 Replied")
    }
}
