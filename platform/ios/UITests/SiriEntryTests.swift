import XCTest

#if DEBUG && canImport(AppIntentsTesting)
import AppIntentsTesting
import notify

@available(iOS 27, *)
final class SiriEntryTests: XCTestCase {
    // 通过系统的 App Intents 跨进程调用，检查真实注册信息和后台返回值。
    @MainActor
    private func backgroundApp() -> (XCUIApplication, IntentDefinitions) {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launchArguments.append("-isolatedSiriLibrary")
        app.launch()
        XCTAssertTrue(app.webViews.firstMatch.buttons["设置"].waitForExistence(timeout: 20))
        let definitions = IntentDefinitions(bundleIdentifier: "com.mindtravel.reduction.ios")
        XCUIDevice.shared.press(.home)
        XCTAssertTrue(app.wait(for: .runningBackground, timeout: 5) || app.state == .runningBackgroundSuspended)
        return (app, definitions)
    }

    @MainActor
    func testBackgroundPlan() async throws {
        let (app, definitions) = backgroundApp()
        let result = try await definitions.intents["TodayInReduction"].makeIntent().run()
        let report: String = try result.value
        XCTAssertTrue(report.hasPrefix("截至今天有") || report == "今天没有未完成的待办。")
        XCTAssertNotEqual(app.state, .runningForeground)
    }

    @MainActor
    func testBackgroundQuestion() async throws {
        let (app, definitions) = backgroundApp()
        let ask = definitions.intents["AskReduction"].makeIntent(message: "  ")
        do {
            _ = try await ask.run()
            XCTFail("空消息不应提交给对话助手")
        } catch {
            XCTAssertTrue(error.localizedDescription.contains("没有听到消息"), error.localizedDescription)
        }
        XCTAssertNotEqual(app.state, .runningForeground)
    }

    #if !targetEnvironment(simulator)
    @MainActor
    func testSiriCanOpenApplication() {
        let (app, _) = backgroundApp()
        let device = XCUIDevice.shared
        defer { device.press(.home) }
        device.siriService.activate(voiceRecognitionText: "打开 Reduction")
        XCTAssertTrue(app.wait(for: .runningForeground, timeout: 10), "系统没有执行打开应用的指令")
        print("REDUCTION_SIRI_TRACE SIR9 Opened")
    }

    @MainActor
    func testSiriSelectsVoiceActionAfterTermination() async throws {
        try await checkVoicePhrase("问一下 Reduction")
    }

    @MainActor
    func testSiriFollowUp() async throws {
        try await checkVoicePhrase("问一下 Reduction", question: "明天是几月几号")
    }

    @MainActor
    private func checkVoicePhrase(_ phrase: String, question: String? = nil) async throws {
        let (app, _) = backgroundApp()
        if question == nil {
            app.terminate()
            XCTAssertTrue(app.wait(for: .notRunning, timeout: 5))
        }
        let device = XCUIDevice.shared
        let requested = expectation(description: "Siri 调用了 Reduction 的主动追问")
        var observer: Int32 = 0
        let status = notify_register_dispatch("com.mindtravel.reduction.ios.tests.siri.prompt", &observer, .main) { _ in
            requested.fulfill()
        }
        XCTAssertEqual(status, UInt32(NOTIFY_STATUS_OK))
        defer {
            notify_cancel(observer)
            device.press(.home)
            app.terminate()
        }
        device.siriService.activate(voiceRecognitionText: phrase)
        await fulfillment(of: [requested], timeout: 12)
        XCTAssertNotEqual(app.state, .runningForeground)
        if let question {
            let answered = expectation(description: "Reduction 已保存这轮问答并返回朗读文本")
            var token: Int32 = 0
            let result = notify_register_dispatch("com.mindtravel.reduction.ios.tests.siri.answered", &token, .main) { _ in
                answered.fulfill()
            }
            XCTAssertEqual(result, UInt32(NOTIFY_STATUS_OK))
            defer { notify_cancel(token) }
            try await Task.sleep(for: .seconds(1))
            device.siriService.activate(voiceRecognitionText: question)
            await fulfillment(of: [answered], timeout: 24)
            XCTAssertNotEqual(app.state, .runningForeground)
            app.activate()
            XCTAssertTrue(app.webViews.firstMatch.staticTexts.matching(NSPredicate(format: "label CONTAINS %@", question))
                .firstMatch.waitForExistence(timeout: 10))
            print("REDUCTION_SIRI_TRACE SIR7 Prompting SIR8 Replied")
        }
    }

    @MainActor
    func testLiveBackgroundMemoAndReturnToConversation() async throws {
        let (app, definitions) = backgroundApp()
        defer { app.terminate() }
        let plan = definitions.intents["TodayInReduction"].makeIntent()
        let initial: String = try await plan.run().value
        XCTAssertTrue(initial == "今天没有未完成的待办。")
        let message = "帮我新增一条今天下午的待办，内容是「验证语音入口」。"
        let ask = definitions.intents["AskReduction"].makeIntent(message: message)
        let answer: String
        do {
            answer = try await ask.run().value
        } catch let error where error.localizedDescription.contains("配置 DeepSeek 助手") {
            throw XCTSkip("设备未配置对话助手")
        }
        XCTAssertFalse(answer.isEmpty)
        XCTAssertNotEqual(app.state, .runningForeground)
        let updated: String = try await plan.run().value
        XCTAssertTrue(updated.contains("1 件待办"))
        XCTAssertTrue(updated.contains("今天 下午，验证语音入口"))
        XCTAssertNotEqual(app.state, .runningForeground)
        app.activate()
        let web = app.webViews.firstMatch
        XCTAssertTrue(web.staticTexts[message].waitForExistence(timeout: 10))
    }
    #endif
}
#endif
