import XCTest

final class PersonaFlowTests: XCTestCase {
    func testBackgroundMotionOn() { exerciseBackground(staticBackground: false) }
    func testBackgroundMotionOff() { exerciseBackground(staticBackground: true) }

    private func exerciseBackground(staticBackground: Bool) {
        let app = XCUIApplication(bundleIdentifier: "com.xsbcjx.knockknock.beta")
        app.launchArguments = staticBackground ? ["--qa-static-background"] : []
        app.launch()
        XCTAssertTrue(app.staticTexts["聊天"].firstMatch.waitForExistence(timeout: 20))
        XCTAssertTrue(app.staticTexts["都市秩序部"].firstMatch.waitForExistence(timeout: 10))
        for _ in 0..<4 {
            app.swipeUp()
            app.swipeDown()
        }
        XCTAssertTrue(app.staticTexts["都市秩序部"].firstMatch.exists)
        // One 8 pt/s cycle on this iPhone requires about 40 seconds.
        Thread.sleep(forTimeInterval: 42)
    }

    func testGroupAuthorizationDoesNotFollowMembers() {
        continueAfterFailure = false
        let app = XCUIApplication(bundleIdentifier: "com.xsbcjx.knockknock.beta")
        app.launchArguments = ["--group-grant-simulator-check"]
        app.launch()
        XCTAssertTrue(app.staticTexts["合成群准备完成"].waitForExistence(timeout: 20))
        app.buttons["合成群 1"].tap()
        let book = app.switches.matching(NSPredicate(format: "label BEGINSWITH %@", "合成群档案")).firstMatch
        XCTAssertTrue(book.waitForExistence(timeout: 10))
        let title = book.label
        XCTAssertEqual(book.value as? String, "0")
        book.coordinate(withNormalizedOffset: CGVector(dx: 0.92, dy: 0.5)).tap()
        XCTAssertEqual(book.value as? String, "1")
        app.buttons["保存"].tap()
        app.buttons["合成群 2"].tap()
        let other = app.switches[title]
        XCTAssertTrue(other.waitForExistence(timeout: 5))
        XCTAssertEqual(other.value as? String, "0")
        app.buttons["取消"].tap()
        app.buttons["合成群 1"].tap()
        let restored = app.switches[title]
        XCTAssertTrue(restored.waitForExistence(timeout: 5))
        XCTAssertEqual(restored.value as? String, "1")
    }

    func testEditPreviewSaveAndRestore() {
        continueAfterFailure = false
        let app = XCUIApplication(bundleIdentifier: "com.xsbcjx.knockknock.beta")
        app.launchArguments = ["--persona-simulator-check"]
        app.launch()
        XCTAssertTrue(app.staticTexts["当前使用版本 1"].waitForExistence(timeout: 20))
        let note = app.textFields["例如，意见不同时会怎么做？"]
        XCTAssertTrue(note.waitForExistence(timeout: 5))
        note.tap()
        note.typeText("Keeps promises")
        app.navigationBars.firstMatch.tap()
        app.buttons["预览变更"].tap()
        XCTAssertTrue(app.navigationBars["确认变更"].waitForExistence(timeout: 5))
        XCTAssertTrue(app.staticTexts.containing(NSPredicate(format: "label CONTAINS %@", "Keeps promises")).firstMatch.exists)
        let save = "保存为新版本并启用"
        app.buttons[save].tap()
        app.buttons.matching(identifier: save).allElementsBoundByIndex.last?.tap()
        XCTAssertTrue(app.staticTexts["当前使用版本 3"].waitForExistence(timeout: 5))
        app.swipeUp()
        app.swipeUp()
        let old = app.buttons.containing(.staticText, identifier: "版本 1").firstMatch
        XCTAssertTrue(old.waitForExistence(timeout: 5))
        old.tap()
        XCTAssertTrue(app.navigationBars["确认变更"].waitForExistence(timeout: 5))
        app.buttons["启用版本 1"].tap()
        app.buttons.matching(identifier: "启用版本 1").allElementsBoundByIndex.last?.tap()
        XCTAssertTrue(app.staticTexts["当前使用版本 1"].waitForExistence(timeout: 5))
    }
}
