import XCTest
import QuartzCore
@testable import ActionHalo

final class RadialMenuWindowTests: GlobalStateTestCase {

    override func setUp() {
        super.setUp()
        isolateStandardUserDefaults(
            keys: ["maxRadialMenuItems", "WheelBackdropEnabled", "ringOpacity"]
        )
    }

    override func tearDown() {
        super.tearDown()
    }

    func testOnlyExplicitKeyboardMenusRequestKeyFocus() throws {
        UserDefaults.standard.set(false, forKey: "WheelBackdropEnabled")
        for keyboardNavigation in [false, true] {
            let window = RadialMenuWindow()
            window.showMenu(
                at: NSPoint(x: 400, y: 300),
                items: makeItems(count: 4),
                selectedText: "hello",
                keyboardNavigation: keyboardNavigation
            )
            XCTAssertEqual(window.canBecomeKey, keyboardNavigation)
            XCTAssertFalse(window.canBecomeMain)
            XCTAssertTrue(window.styleMask.contains(.nonactivatingPanel))
            if keyboardNavigation {
                let menu = try XCTUnwrap(renderedMenuView(in: window))
                XCTAssertTrue(window.firstResponder === menu)
            }
            window.hideMenu()
            XCTAssertFalse(window.canBecomeKey)
        }
    }

    func testCenterHintsFollowTheCurrentInputEvenWithinTheSameSector() throws {
        isolateStandardUserDefaults(keys: ["AppLanguage"])
        for (language, idle, keyboard, hover, pressed) in [
            ("en", "Click center to close", "01  ↵ Run · Esc Close", "01  Click to select", "01  Release to select"),
            ("zh-Hans", "点圆心关闭", "01  回车执行 · Esc 关闭", "01  点击执行", "01  松开执行")
        ] {
            UserDefaults.standard.set(language, forKey: "AppLanguage")
            let window = RadialMenuWindow()
            defer { window.hideMenu() }
            window.showMenu(at: NSPoint(x: 400, y: 300), items: makeItems(count: 4), selectedText: "hello")
            let view = try XCTUnwrap(renderedMenuView(in: window))
            let hint = try XCTUnwrap(view.layer?.sublayers?.compactMap { $0 as? CATextLayer }.last)
            func check(_ text: String) {
                XCTAssertEqual(hint.string as? String, text)
                let font = NSFont.monospacedSystemFont(ofSize: hint.fontSize, weight: .semibold)
                XCTAssertLessThanOrEqual((text as NSString).size(withAttributes: [.font: font]).width, hint.bounds.width)
            }
            check(idle)
            view.prepareForKeyboardNavigation()
            check(keyboard)
            let target = view.convert(NSPoint(x: view.trackingCenter.x + 80, y: view.trackingCenter.y + 80), to: nil)
            view.mouseMoved(with: try mouseEvent(.mouseMoved, at: target, in: window))
            check(hover)
            view.mouseDown(with: try mouseEvent(.leftMouseDown, at: target, in: window))
            check(pressed)
            view.mouseDragged(with: try mouseEvent(.leftMouseDragged, at: target, in: window))
            check(pressed)
        }
    }

    func testStandardWheelShowsThePageControlHintAndResetsItOnPageChange() throws {
        isolateStandardUserDefaults(keys: ["AppLanguage"])
        UserDefaults.standard.set("zh-Hans", forKey: "AppLanguage")
        UserDefaults.standard.set(false, forKey: "WheelBackdropEnabled")
        UserDefaults.standard.set(6, forKey: "maxRadialMenuItems")
        let window = RadialMenuWindow()
        defer { window.hideMenu() }
        window.showMenu(at: NSPoint(x: 400, y: 300), items: makeItems(count: 8), selectedText: "hello")
        let view = try XCTUnwrap(renderedMenuView(in: window))
        let hint = try XCTUnwrap(view.layer?.sublayers?.compactMap { $0 as? CATextLayer }.last)
        let target = view.convert(NSPoint(x: view.trackingCenter.x - 54, y: view.trackingCenter.y + 94), to: nil)
        view.mouseMoved(with: try mouseEvent(.mouseMoved, at: target, in: window))
        XCTAssertEqual(hint.string as? String, "06  点击执行")
        view.mouseDown(with: try mouseEvent(.leftMouseDown, at: target, in: window))
        XCTAssertEqual(hint.string as? String, "06  松开执行")
        view.mouseUp(with: try mouseEvent(.leftMouseUp, at: target, in: window))
        XCTAssertTrue(matchesPagePrev(view.menuItems.first))
        XCTAssertEqual(hint.string as? String, "点圆心关闭")
    }

    func testKeyboardSelectionReleasesFocusBeforeActionCallback() throws {
        UserDefaults.standard.set(true, forKey: "WheelBackdropEnabled")
        let window = RadialMenuWindow()
        window.showMenu(
            at: NSPoint(x: 400, y: 300),
            items: makeItems(count: 4),
            selectedText: "hello",
            keyboardNavigation: true
        )
        let menu = try XCTUnwrap(renderedMenuView(in: window))
        let selected = expectation(description: "Action runs after keyboard focus is released")
        var callbackRan = false
        window.onItemSelected = { _ in
            callbackRan = true
            XCTAssertFalse(window.isVisible)
            XCTAssertFalse(window.canBecomeKey)
            selected.fulfill()
        }

        menu.onItemSelected?(try XCTUnwrap(menu.menuItems.first))
        XCTAssertFalse(window.isVisible, "Do not keep key focus during the backdrop fade-out")
        XCTAssertFalse(callbackRan, "Allow one main-loop turn for source focus to be published")
        wait(for: [selected], timeout: 1)
        window.hideMenu()
    }

    func testKeyboardPaginationKeepsMenuFocused() throws {
        UserDefaults.standard.set(6, forKey: "maxRadialMenuItems")
        UserDefaults.standard.set(false, forKey: "WheelBackdropEnabled")
        let window = RadialMenuWindow()
        window.showMenu(
            at: NSPoint(x: 400, y: 300),
            items: makeItems(count: 10),
            selectedText: "hello",
            keyboardNavigation: true
        )
        let menu = try XCTUnwrap(renderedMenuView(in: window))
        let target = menu.convert(NSPoint(x: menu.trackingCenter.x - 54, y: menu.trackingCenter.y + 94), to: nil)
        menu.mouseDown(with: try mouseEvent(.leftMouseDown, at: target, in: window))
        for isRepeat in [false, true] {
            menu.keyDown(with: try XCTUnwrap(NSEvent.keyEvent(
                with: .keyDown, location: .zero, modifierFlags: [], timestamp: 1,
                windowNumber: window.windowNumber, context: nil, characters: "\r",
                charactersIgnoringModifiers: "\r", isARepeat: isRepeat, keyCode: 36
            )))
        }
        menu.mouseUp(with: try mouseEvent(.leftMouseUp, at: target, in: window))
        XCTAssertTrue(matchesPagePrev(menu.menuItems.first))
        XCTAssertEqual(menu.menuItems.dropFirst().first?.title, "Item 6")
        XCTAssertTrue(window.canBecomeKey)
        XCTAssertTrue(window.firstResponder === menu)
        XCTAssertTrue(window.isVisible)
        menu.onItemSelected?(try XCTUnwrap(menu.menuItems.first))
        XCTAssertEqual(menu.menuItems.first?.title, "Item 1")
        XCTAssertTrue(window.canBecomeKey)
        XCTAssertTrue(window.firstResponder === menu)
        window.hideMenu()
    }

    func testNewPresentationCancelsDeferredKeyboardSelection() throws {
        UserDefaults.standard.set(false, forKey: "WheelBackdropEnabled")
        let window = RadialMenuWindow()
        let items = makeItems(count: 4)
        window.showMenu(
            at: NSPoint(x: 400, y: 300), items: items, selectedText: "old",
            keyboardNavigation: true
        )
        let menu = try XCTUnwrap(renderedMenuView(in: window))
        var selectionCount = 0
        window.onItemSelected = { _ in selectionCount += 1 }
        menu.onItemSelected?(try XCTUnwrap(menu.menuItems.first))
        window.showMenu(at: NSPoint(x: 400, y: 300), items: items, selectedText: "new")
        let nextTurn = expectation(description: "Deferred selection has been checked")
        DispatchQueue.main.async { nextTurn.fulfill() }
        wait(for: [nextTurn], timeout: 1)
        XCTAssertEqual(selectionCount, 0)
        XCTAssertFalse(window.canBecomeKey)
        window.hideMenu()
    }

    func testExplicitHideCancelsDeferredKeyboardSelection() throws {
        UserDefaults.standard.set(false, forKey: "WheelBackdropEnabled")
        let window = RadialMenuWindow()
        let items = makeItems(count: 4)
        window.showMenu(
            at: NSPoint(x: 400, y: 300), items: items, selectedText: "old",
            keyboardNavigation: true
        )
        let menu = try XCTUnwrap(renderedMenuView(in: window))
        var selectionCount = 0
        window.onItemSelected = { _ in selectionCount += 1 }

        menu.onItemSelected?(try XCTUnwrap(menu.menuItems.first))
        window.hideMenu()
        let nextTurn = expectation(description: "Hidden menu's queued selection was checked")
        DispatchQueue.main.async { nextTurn.fulfill() }
        wait(for: [nextTurn], timeout: 1)

        XCTAssertEqual(selectionCount, 0)
        XCTAssertFalse(window.isVisible)
    }

    func testNewPresentationCancelsOldDismissAndCurrentDismissRunsOnce() throws {
        UserDefaults.standard.set(false, forKey: "WheelBackdropEnabled")
        let window = RadialMenuWindow()
        let items = makeItems(count: 4)
        window.showMenu(at: NSPoint(x: 400, y: 300), items: items, selectedText: "old")
        defer { window.hideMenu() }
        let menu = try XCTUnwrap(renderedMenuView(in: window))
        var dismissalCount = 0
        window.onDismissRequested = { dismissalCount += 1 }

        menu.onDismissRequested?()
        window.showMenu(at: NSPoint(x: 400, y: 300), items: items, selectedText: "new")
        let oldDismissChecked = expectation(description: "Previous presentation's dismissal was checked")
        DispatchQueue.main.async { oldDismissChecked.fulfill() }
        wait(for: [oldDismissChecked], timeout: 1)
        XCTAssertEqual(dismissalCount, 0)

        menu.onDismissRequested?()
        menu.onDismissRequested?()
        let currentDismissChecked = expectation(description: "Current presentation's dismissal was checked")
        DispatchQueue.main.async { currentDismissChecked.fulfill() }
        wait(for: [currentDismissChecked], timeout: 1)
        XCTAssertEqual(dismissalCount, 1)
    }

    func testShowMenuWithoutPaginationKeepsOriginalItems() {
        UserDefaults.standard.set(6, forKey: "maxRadialMenuItems")

        let window = RadialMenuWindow()
        let items = makeItems(count: 4)
        window.showMenu(at: NSPoint(x: 400, y: 300), items: items, selectedText: "hello")

        let renderedItems = renderedMenuItems(in: window)
        XCTAssertEqual(renderedItems.map(\.title), items.map(\.title))
        XCTAssertFalse(renderedItems.contains { item in
            if case .pageNext = item.action { return true }
            if case .pagePrev = item.action { return true }
            return false
        })

        window.hideMenu()
    }

    func testShowMenuAddsNextControlOnFirstPageWhenNeeded() {
        UserDefaults.standard.set(6, forKey: "maxRadialMenuItems")

        let window = RadialMenuWindow()
        window.showMenu(at: NSPoint(x: 400, y: 300), items: makeItems(count: 10), selectedText: "hello")

        let renderedItems = renderedMenuItems(in: window)
        XCTAssertEqual(renderedItems.count, 6)
        XCTAssertEqual(renderedItems.dropLast().map(\.title), ["Item 1", "Item 2", "Item 3", "Item 4", "Item 5"])
        XCTAssertTrue(matchesPageNext(renderedItems.last))

        window.hideMenu()
    }

    func testShowMenuIsImmediatelyVisibleWithoutEntranceAnimations() throws {
        UserDefaults.standard.set(0.25, forKey: "ringOpacity")
        for backdropEnabled in [true, false] {
            UserDefaults.standard.set(backdropEnabled, forKey: "WheelBackdropEnabled")
            let window = RadialMenuWindow()
            window.showMenu(at: NSPoint(x: 400, y: 300), items: makeItems(count: 4), selectedText: "hello")
            defer { window.hideMenu() }

            let menu = try XCTUnwrap(renderedMenuView(in: window))
            let menuLayer = try XCTUnwrap(menu.layer)
            let glass = try XCTUnwrap(window.contentView?.subviews.compactMap { $0 as? NSVisualEffectView }.first)
            let backdrop = try XCTUnwrap(window.contentView?.subviews.first)
            let vignette = try XCTUnwrap(backdrop.layer?.sublayers?.first)

            XCTAssertTrue(window.isVisible)
            XCTAssertEqual(window.alphaValue, 1.0, accuracy: 0.001)
            XCTAssertEqual(menu.alphaValue, 1.0, accuracy: 0.001)
            XCTAssertTrue(CATransform3DIsIdentity(menuLayer.transform))
            XCTAssertTrue(menuLayer.animationKeys()?.isEmpty ?? true)
            XCTAssertEqual(glass.alphaValue, backdropEnabled ? 1.0 : 0.25, accuracy: 0.001)
            XCTAssertEqual(backdrop.alphaValue, backdropEnabled ? 0.94 : 0, accuracy: 0.001)
            XCTAssertEqual(vignette.opacity, backdropEnabled ? 0.72 : 0, accuracy: 0.001)
            XCTAssertTrue(vignette.animationKeys()?.isEmpty ?? true)
        }
    }

    func testSelectingNextPageShowsPreviousAndRemainingItems() throws {
        UserDefaults.standard.set(6, forKey: "maxRadialMenuItems")

        let window = RadialMenuWindow()
        window.showMenu(at: NSPoint(x: 400, y: 300), items: makeItems(count: 10), selectedText: "hello")

        let radialMenuView = try XCTUnwrap(renderedMenuView(in: window))
        radialMenuView.onItemSelected?(RadialMenuItem(title: "Next", iconName: "arrow.uturn.forward", action: .pageNext))

        let renderedItems = renderedMenuItems(in: window)
        XCTAssertEqual(renderedItems.count, 6)
        XCTAssertTrue(matchesPagePrev(renderedItems.first))
        XCTAssertEqual(Array(renderedItems.dropFirst().dropLast()).map(\.title), ["Item 6", "Item 7", "Item 8", "Item 9"])
        XCTAssertTrue(matchesPageNext(renderedItems.last))

        window.hideMenu()
    }

    func testDismissRequestIsDelegatedToWindowOwner() {
        let window = RadialMenuWindow()
        window.showMenu(
            at: NSPoint(x: 400, y: 300),
            items: makeItems(count: 4),
            selectedText: "hello"
        )
        var requestCount = 0
        window.onDismissRequested = {
            requestCount += 1
        }

        window.requestDismissal()
        window.requestDismissal()

        XCTAssertEqual(requestCount, 1)
        XCTAssertTrue(window.isVisible)
        window.hideMenu()
    }

    func testMouseReleaseRequiresAPressInTheCurrentPresentationAndDispatchesOnlyOnce() throws {
        UserDefaults.standard.set(false, forKey: "WheelBackdropEnabled")
        let window = RadialMenuWindow()
        let items = makeItems(count: 4)
        let anchor = NSPoint(x: 400, y: 300)
        window.showMenu(at: anchor, items: items, selectedText: "first")
        defer { window.hideMenu() }
        let view = try XCTUnwrap(renderedMenuView(in: window))
        var selections: [String] = []
        window.onItemSelected = { selections.append($0.title) }
        let radius = (view.innerRadius + view.outerRadius) / 2
        let point = view.convert(NSPoint(
            x: view.trackingCenter.x + radius * cos(.pi / 4),
            y: view.trackingCenter.y + radius * sin(.pi / 4)
        ), to: nil)
        let press = try mouseEvent(.leftMouseDown, at: point, in: window)
        let release = try mouseEvent(.leftMouseUp, at: point, in: window)

        XCTAssertTrue(view.acceptsFirstMouse(for: press))
        view.mouseDown(with: press)
        window.showMenu(at: anchor, items: items, selectedText: "second")
        view.mouseUp(with: release)
        XCTAssertTrue(selections.isEmpty)
        view.mouseDown(with: press)
        view.mouseUp(with: release)
        view.mouseUp(with: release)
        XCTAssertEqual(selections, ["Item 1"])
    }

    func testDirectionalDragsAndDirectPressesUseDifferentHitAreas() throws {
        let window = RadialMenuWindow()
        defer { window.hideMenu() }
        let anchor = NSPoint(x: 400, y: 300)
        let first = NSPoint(x: 80, y: 80)
        let second = NSPoint(x: 80, y: -80)
        let shortSwipe = NSPoint(x: 13, y: 13)
        let cases: [(String, NSPoint, NSPoint, NSPoint, String?)] = [
            ("drag to another action", first, first, second, "Item 2"),
            ("drag past another action", first, second, NSPoint(x: 120, y: -120), "Item 2"),
            ("small drift across an action boundary", NSPoint(x: 100, y: 7), NSPoint(x: 100, y: 1), NSPoint(x: 100, y: -5), nil),
            ("drag from blank padding", NSPoint(x: 135, y: 45), first, second, nil),
            ("short directional swipe", .zero, .zero, shortSwipe, "Item 1"),
            ("return to center", .zero, shortSwipe, NSPoint(x: 9, y: 9), nil),
            ("release at the center deadzone boundary", first, shortSwipe, NSPoint(x: 16, y: 0), nil)
        ]
        for (gesture, start, middle, end, expected) in cases {
            window.showMenu(at: anchor, items: makeItems(count: 4), selectedText: "hello")
            let view = try XCTUnwrap(renderedMenuView(in: window))
            var selections: [String] = []
            window.onItemSelected = { selections.append($0.title) }
            func point(_ offset: NSPoint) -> NSPoint {
                view.convert(NSPoint(x: view.trackingCenter.x + offset.x, y: view.trackingCenter.y + offset.y), to: nil)
            }
            view.mouseDown(with: try mouseEvent(.leftMouseDown, at: point(start), in: window))
            view.mouseDragged(with: try mouseEvent(.leftMouseDragged, at: point(middle), in: window))
            view.mouseUp(with: try mouseEvent(.leftMouseUp, at: point(end), in: window))
            XCTAssertEqual(selections, expected.map { [$0] } ?? [], gesture)
        }
    }

    func testGapsDisabledActionsAndBoundaryJitterAllowAnotherClickInTheSameMenu() throws {
        let window = RadialMenuWindow()
        defer { window.hideMenu() }
        var items = makeItems(count: 4)
        items[2].isExecutable = false
        window.showMenu(at: NSPoint(x: 400, y: 300), items: items, selectedText: "hello")
        let view = try XCTUnwrap(renderedMenuView(in: window))
        var selections: [String] = []
        window.onItemSelected = { selections.append($0.title) }
        func point(_ x: CGFloat, _ y: CGFloat) -> NSPoint {
            view.convert(NSPoint(x: view.trackingCenter.x + x, y: view.trackingCenter.y + y), to: nil)
        }
        for (press, release) in [
            (point(100, 2), point(100, 2)),       // Gap between items 1 and 2.
            (point(-80, -80), point(-80, -80)),   // Disabled item 3.
            (point(100, 7), point(100, -5))       // Small drift from item 1 to item 2.
        ] {
            view.mouseDown(with: try mouseEvent(.leftMouseDown, at: press, in: window))
            view.mouseUp(with: try mouseEvent(.leftMouseUp, at: release, in: window))
            XCTAssertTrue(selections.isEmpty)
        }
        let action = point(80, 80)
        view.mouseDown(with: try mouseEvent(.leftMouseDown, at: action, in: window))
        view.mouseUp(with: try mouseEvent(.leftMouseUp, at: action, in: window))
        XCTAssertEqual(selections, ["Item 1"])
    }

    func testCenterDragCanOvershootTheVisibleRing() throws {
        UserDefaults.standard.set(false, forKey: "WheelBackdropEnabled")
        let window = RadialMenuWindow()
        window.showMenu(at: NSPoint(x: 400, y: 300), items: makeItems(count: 4), selectedText: "hello")
        defer { window.hideMenu() }
        let view = try XCTUnwrap(renderedMenuView(in: window))
        let contentView = try XCTUnwrap(window.contentView)
        var selections = 0
        window.onItemSelected = { _ in selections += 1 }
        let radius = view.outerRadius + 59
        let point = view.convert(NSPoint(
            x: view.trackingCenter.x + radius * cos(.pi / 4),
            y: view.trackingCenter.y + radius * sin(.pi / 4)
        ), to: nil)
        XCTAssertTrue(contentView.hitTest(point) === view)
        view.mouseDown(with: try mouseEvent(.leftMouseDown, at: view.convert(view.trackingCenter, to: nil), in: window))
        view.mouseDragged(with: try mouseEvent(.leftMouseDragged, at: point, in: window))
        view.mouseUp(with: try mouseEvent(.leftMouseUp, at: point, in: window))
        XCTAssertEqual(selections, 1)
    }

    private func mouseEvent(_ type: NSEvent.EventType, at point: NSPoint, in window: NSWindow) throws -> NSEvent {
        try XCTUnwrap(NSEvent.mouseEvent(
            with: type, location: point, modifierFlags: [], timestamp: 1,
            windowNumber: window.windowNumber, context: nil, eventNumber: 1,
            clickCount: 1, pressure: 0
        ))
    }

    func testInvalidStoredPageSizeFallsBackToDefault() {
        XCTAssertEqual(RadialMenuWindow.validatedPageSize(0), 12)
        XCTAssertEqual(RadialMenuWindow.validatedPageSize(1), 12)
        XCTAssertEqual(RadialMenuWindow.validatedPageSize(2), 12)
        XCTAssertEqual(RadialMenuWindow.validatedPageSize(999), 12)
        XCTAssertEqual(RadialMenuWindow.validatedPageSize(6), 6)
        XCTAssertEqual(RadialMenuWindow.validatedPageSize(16), 16)
    }

    private func renderedMenuView(in window: RadialMenuWindow) -> RadialMenuView? {
        window.contentView?.subviews.compactMap { $0 as? RadialMenuView }.first
    }

    private func renderedMenuItems(in window: RadialMenuWindow) -> [RadialMenuItem] {
        renderedMenuView(in: window)?.menuItems ?? []
    }

    private func makeItems(count: Int) -> [RadialMenuItem] {
        (1...count).map { index in
            RadialMenuItem(title: "Item \(index)", iconName: "star", action: .builtIn(.copy))
        }
    }

    private func matchesPageNext(_ item: RadialMenuItem?) -> Bool {
        guard let item else { return false }
        if case .pageNext = item.action { return true }
        return false
    }

    private func matchesPagePrev(_ item: RadialMenuItem?) -> Bool {
        guard let item else { return false }
        if case .pagePrev = item.action { return true }
        return false
    }
}
