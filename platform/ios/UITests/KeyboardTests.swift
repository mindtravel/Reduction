import XCTest

final class KeyboardTests: XCTestCase {
    @MainActor
    func testKeyboardKeepsComposerVisible() {
        continueAfterFailure = false
        let app = XCUIApplication()
        app.launch()
        let web = app.webViews.firstMatch
        let mic = web.buttons["长按说话，轻点出键盘"]
        XCTAssertTrue(mic.waitForExistence(timeout: 15))
        let top = web.buttons["设置"]
        let original = top.frame
        let full = web.frame
        mic.tap()
        let editor = web.textViews.firstMatch
        XCTAssertTrue(editor.waitForExistence(timeout: 4))
        let keyboard = app.keyboards.firstMatch
        XCTAssertTrue(keyboard.waitForExistence(timeout: 4))
        let bars = app.toolbars.allElementsBoundByIndex.map(\.frame)
        let keyTop = keyboard.frame.minY
        let edge = bars.filter { $0.minY > original.maxY && $0.minY < keyTop }.map(\.minY).min() ?? keyTop
        print("Keyboard geometry", full, web.frame, original, top.frame, editor.frame, keyTop, bars)
        XCTAssertTrue(editor.isHittable)
        XCTAssertTrue(top.isHittable)
        XCTAssertEqual(top.frame.minY, original.minY, accuracy: 2)
        XCTAssertGreaterThan(editor.frame.minY, top.frame.maxY)
        XCTAssertEqual(web.frame.minY,full.minY,accuracy:1)
        XCTAssertLessThanOrEqual(web.frame.maxY,keyTop + 1)
        XCTAssertLessThanOrEqual(editor.frame.maxY,web.frame.maxY + 1)
        XCTAssertGreaterThan(editor.frame.maxY,web.frame.maxY - 48)
        XCTAssertLessThanOrEqual(editor.frame.maxY,edge + 1)
        XCTAssertGreaterThan(editor.frame.maxY,edge - 90)
        print("REDUCTION_VIEW_TRACE KEY1 Typing")
        web.buttons["切换到语音"].tap()
        XCTAssertTrue(keyboard.waitForNonExistence(timeout: 4))
        XCTAssertTrue(mic.isHittable)
        XCTAssertEqual(web.frame.height,full.height,accuracy:2)
        print("REDUCTION_VIEW_TRACE KEY2 Rest")
    }
}
