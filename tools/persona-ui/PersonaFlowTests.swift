import XCTest
import UIKit

final class PersonaFlowTests: XCTestCase {
    func testOfflineRestoreRecallAndKnowledgeStatus() {
        let app = XCUIApplication(bundleIdentifier: "com.xsbcjx.knockknock.beta")
        app.launchArguments = ["--persona-offline-restore-check"]
        app.launch()
        let result = app.staticTexts["persona-offline-restore-summary"]
        XCTAssertTrue(result.waitForExistence(timeout: 20))
        let finished = NSPredicate(format: "label != %@", "pending")
        expectation(for: finished, evaluatedWith: result)
        waitForExpectations(timeout: 60)
        let summary = XCTAttachment(string: result.label)
        summary.name = "persona-offline-restore-summary"
        summary.lifetime = .keepAlways
        add(summary)
        XCTAssertTrue(result.label.hasPrefix("KNOWLEDGE "))
        XCTAssertTrue(result.label.contains("PASS recall and scope"))
        XCTAssertTrue(result.label.contains("UNCHANGED=true"))
    }

    func testSyntheticToneAndModelMeasurement() {
        let app = XCUIApplication(bundleIdentifier: "com.xsbcjx.knockknock.beta")
        app.launchArguments = ["--persona-device-evaluation"]
        app.launch()
        let tone = app.staticTexts["persona-qa-tone"]
        XCTAssertTrue(tone.waitForExistence(timeout: 20))
        let ready = NSPredicate(format: "label == %@", "PASS tone")
        expectation(for: ready, evaluatedWith: tone)
        waitForExpectations(timeout: 15)

        let network = app.staticTexts["persona-qa-network"]
        let finished = NSPredicate(format: "label != %@", "pending")
        expectation(for: finished, evaluatedWith: network)
        waitForExpectations(timeout: 300)
        let result = XCTAttachment(string: network.label)
        result.name = "persona-provider-measurements"
        result.lifetime = .keepAlways
        add(result)
        XCTAssertTrue(network.label.hasPrefix("IMPORT "))
        if network.label.contains("NO_CONFIGURED_MODEL") {
            return
        }
        XCTAssertTrue(network.label.contains("PASS recall and scope"))
        let samples = network.label.split(separator: "\n").filter { $0.hasPrefix("private ") || $0.hasPrefix("group ") }
        XCTAssertEqual(samples.count, 12)
        XCTAssertTrue(samples.allSatisfy {
            let fields = $0.split(separator: " ")
            return fields.count == 6 && fields.suffix(3).allSatisfy { Int($0) != nil }
        }, "部分请求缺少供应商用量或流式首段数据")
        XCTAssertTrue(network.label.contains("TONE attempted="))
    }

    func testBackgroundResumesAfterNavigationAndTabSwitches() {
        let app = XCUIApplication(bundleIdentifier: "com.xsbcjx.knockknock.beta")
        app.launch()
        XCTAssertTrue(app.buttons["会话菜单"].waitForExistence(timeout: 20))

        for _ in 0..<3 {
            for name in ["联系人", "功能", "设置", "聊天"] {
                let tab = app.buttons[name].firstMatch
                XCTAssertTrue(tab.waitForExistence(timeout: 8))
                tab.tap()
            }
        }

        app.buttons["联系人"].tap()
        let role = app.descendants(matching: .any).matching(
            NSPredicate(format: "label BEGINSWITH %@", "角色 Fairy，")
        ).firstMatch
        XCTAssertTrue(role.waitForExistence(timeout: 8))
        role.tap()
        let persona = app.buttons["人格档案"]
        XCTAssertTrue(persona.waitForExistence(timeout: 8))
        persona.tap()
        XCTAssertTrue(app.navigationBars["人格档案"].waitForExistence(timeout: 8))
        app.buttons["关闭"].tap()
        let back = app.buttons["返回"].firstMatch
        XCTAssertTrue(back.waitForExistence(timeout: 8))
        back.tap()

        app.buttons["聊天"].tap()
        XCTAssertTrue(app.buttons["会话菜单"].waitForExistence(timeout: 8))
        let first = backgroundSample()
        Thread.sleep(forTimeInterval: 1.5)
        let second = backgroundSample()
        XCTAssertEqual(first.count, second.count)
        let changed = zip(first, second).filter { abs(Int($0) - Int($1)) >= 4 }.count
        XCTAssertGreaterThan(changed, first.count / 20, "顶部字带应在返回聊天页后继续移动")
    }

    private func backgroundSample() -> [UInt8] {
        guard let screen = XCUIScreen.main.screenshot().image.cgImage,
              let patch = screen.cropping(to: CGRect(
                x: CGFloat(screen.width) * 0.42,
                y: CGFloat(screen.height) * 0.085,
                width: CGFloat(screen.width) * 0.25,
                height: CGFloat(screen.height) * 0.03
              )),
              let context = CGContext(
                data: nil, width: 48, height: 16, bitsPerComponent: 8, bytesPerRow: 48,
                space: CGColorSpaceCreateDeviceGray(), bitmapInfo: CGImageAlphaInfo.none.rawValue
              ),
              let pixels = context.data else {
            XCTFail("无法读取背景截图")
            return []
        }
        context.draw(patch, in: CGRect(x: 0, y: 0, width: 48, height: 16))
        return Array(UnsafeBufferPointer(start: pixels.assumingMemoryBound(to: UInt8.self), count: 48 * 16))
    }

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
        XCTAssertTrue(app.staticTexts["自定义档案 · 当前版本 1"].waitForExistence(timeout: 20))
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
        XCTAssertTrue(app.staticTexts["自定义档案 · 当前版本 3"].waitForExistence(timeout: 5))
        app.swipeUp()
        app.swipeUp()
        let history = app.buttons["历史版本"]
        XCTAssertTrue(history.waitForExistence(timeout: 5))
        history.tap()
        app.swipeUp()
        let old = app.buttons.containing(.staticText, identifier: "版本 1").firstMatch
        XCTAssertTrue(old.waitForExistence(timeout: 5))
        old.tap()
        XCTAssertTrue(app.navigationBars["确认变更"].waitForExistence(timeout: 5))
        app.buttons["启用版本 1"].tap()
        app.buttons.matching(identifier: "启用版本 1").allElementsBoundByIndex.last?.tap()
        XCTAssertTrue(app.staticTexts["自定义档案 · 当前版本 1"].waitForExistence(timeout: 5))
    }

#if targetEnvironment(simulator)
    // These checks create local sample data and require the default, unedited Belle profile.
    private func requireGlossarySimulator() throws {
        try XCTSkipUnless(ProcessInfo.processInfo.environment["SIMULATOR_DEVICE_NAME"] == "Knock Beta Glossary QA",
                          "Run only in the dedicated Knock Beta Glossary QA simulator.")
    }

    @MainActor private func launch(_ url: String) -> XCUIApplication {
        let app = XCUIApplication(bundleIdentifier: "com.xsbcjx.knockknock.beta")
        app.launchArguments = ["--open-url", "knockbeta://" + url]
        app.launch()
        return app
    }

    @MainActor func testRegularGroupsWithoutTemporaryEntry() throws {
        try requireGlossarySimulator()
        continueAfterFailure = false
        let app = launch("contacts")
        XCTAssertTrue(app.buttons["新建角色"].waitForExistence(timeout: 20))
        XCTAssertFalse(app.buttons["临时群聊"].exists)
        app.buttons["群聊"].firstMatch.tap()
        XCTAssertTrue(app.buttons["新建群聊"].waitForExistence(timeout: 8))
        app.buttons["展开群聊分区"].firstMatch.tap()
        let group = app.buttons.matching(NSPredicate(format: "label BEGINSWITH %@", "群聊 ")).firstMatch
        XCTAssertTrue(group.waitForExistence(timeout: 10))
        group.tap()
        XCTAssertTrue(app.buttons["群成员"].waitForExistence(timeout: 10))
        app.buttons["更多群聊操作"].tap()
        XCTAssertTrue(app.buttons["清空聊天记录"].firstMatch.waitForExistence(timeout: 5))
        XCTAssertFalse(app.buttons["删除临时群"].exists)
    }
    @MainActor func testRetiredGroupLinksStayOnHome() throws {
        try requireGlossarySimulator()
        continueAfterFailure = false
        for path in ["group/tmpgroup_demo", "chat?sessionId=tmpgroup_demo"] {
            let app = launch(path)
            XCTAssertTrue(app.buttons["会话菜单"].waitForExistence(timeout: 20))
            Thread.sleep(forTimeInterval: 3)
            XCTAssertTrue(app.buttons["会话菜单"].isHittable)
            XCTAssertFalse(app.buttons["群成员"].exists)
        }
    }

    @MainActor func testBelleBuiltinPreview() throws {
        try requireGlossarySimulator()
        continueAfterFailure = false
        let app = launch("role/zzz063")
        let open = app.buttons["人格档案"].firstMatch
        XCTAssertTrue(open.waitForExistence(timeout: 22))
        open.tap()
        XCTAssertTrue(app.staticTexts["内置档案 · 当前版本 1"].firstMatch.waitForExistence(timeout: 10))
        XCTAssertTrue(app.staticTexts["5 项性格 · 3 项原则 · 3 项设定"].firstMatch.exists)
        app.buttons["预览变更"].firstMatch.tap()
        XCTAssertTrue(app.navigationBars["确认变更"].firstMatch.waitForExistence(timeout: 6))
    }
    @MainActor func testBundledGlossaryIndexAndRecall() throws {
        try requireGlossarySimulator()
        continueAfterFailure = false
        let app = launch("features/knowledge")
        let row = app.buttons.matching(NSPredicate(format: "label CONTAINS %@", "成年伴侣亲密活动")).firstMatch
        XCTAssertTrue(row.waitForExistence(timeout: 20))
        let custom = app.buttons.matching(NSPredicate(format: "label CONTAINS %@", "Workshop")).firstMatch
        if !custom.exists {
            app.buttons["新建知识库"].firstMatch.tap()
            let name = app.textFields["知识库名称"].firstMatch
            XCTAssertTrue(name.waitForExistence(timeout: 8))
            name.tap()
            name.typeText("Workshop")
            let content = app.textViews["知识库正文"].firstMatch
            content.tap()
            content.typeText("Synthetic workshop. The electric bicycle is orange.")
            let create = app.buttons["创建知识库"].firstMatch
            if !create.isHittable { app.swipeUp() }
            create.tap()
            XCTAssertTrue(custom.waitForExistence(timeout: 15))
        }
        XCTAssertTrue(row.waitForExistence(timeout: 5))
        XCTAssertLessThan(custom.frame.maxY, row.frame.minY + 1)
        row.tap()
        let search = app.textFields["搜索名称、别名或正文"].firstMatch
        XCTAssertTrue(search.waitForExistence(timeout: 10))
        search.tap()
        search.typeText("butterfly kiss")
        let entry = app.descendants(matching: .any).matching(NSPredicate(format: "label CONTAINS %@", "蝴蝶吻")).firstMatch
        XCTAssertTrue(entry.waitForExistence(timeout: 6))
        entry.tap()
        app.buttons["召回测试"].firstMatch.tap()
        let typed = app.textFields["输入一句话或一个别名"].firstMatch
        XCTAssertTrue(typed.waitForExistence(timeout: 5))
        typed.tap()
        typed.typeText("French kiss")
        app.buttons["测试召回"].firstMatch.tap()
        XCTAssertTrue(app.staticTexts.matching(NSPredicate(format: "label CONTAINS %@", "法式接吻")).firstMatch.waitForExistence(timeout: 6))
        app.buttons["关联角色"].firstMatch.tap()
        XCTAssertTrue(app.textFields["查找角色"].firstMatch.waitForExistence(timeout: 6))
    }
#endif
}
