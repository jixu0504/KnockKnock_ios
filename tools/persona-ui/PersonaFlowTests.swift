import XCTest

final class PersonaFlowTests: XCTestCase {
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
