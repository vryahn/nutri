import Network
import OSLog
import XCTest

extension NutriUITests {
    @objc
    @MainActor
    func testManualReleaseDemoLaunchPerformance() throws {
        guard ProcessInfo.processInfo.environment["NUTRI_TEST_RELEASE_LAUNCH"] == "1" else {
            throw XCTSkip("Requires the separately installed Release QA app and its seeded demo.")
        }
        let app = try launchRemoteDiary(allowDemoLogin: true)
        app.terminate()
        let options = XCTMeasureOptions()
        options.iterationCount = 10
        measure(metrics: [XCTApplicationLaunchMetric(waitUntilResponsive: true)], options: options) {
            app.launch()
        }
        XCTAssertTrue(app.buttons["today.add"].waitForExistence(timeout: 10))
    }

    @objc
    @MainActor
    func testManualWiFiCellularWiFiPublicContract() async throws {
        guard ProcessInfo.processInfo.environment["NUTRI_TEST_REAL_NETWORK"] == "1" else {
            throw XCTSkip("Requires an operator and a USB data connection.")
        }
        #if targetEnvironment(simulator)
        throw XCTSkip("Requires an iPhone with a cellular data plan.")
        #else
        let monitor = NWPathMonitor()
        monitor.start(queue: DispatchQueue(label: "nutri.qa.network-path"))
        defer { monitor.cancel() }

        let resumeOnCellular = ProcessInfo.processInfo.environment["NUTRI_TEST_RESUME_CELLULAR"] == "1"
        if resumeOnCellular {
            try await publicContract(on: .cellular, stage: "resumed on cellular", monitor: monitor, timeout: .seconds(60))
        } else {
            try await publicContract(on: .wifi, stage: "initial Wi-Fi", monitor: monitor, timeout: .seconds(20))
        }
        let remoteDemo: XCUIApplication?
        if ProcessInfo.processInfo.environment["NUTRI_TEST_REMOTE_DEMO"] == "1" {
            remoteDemo = try prepareRemoteDiaryEntry()
        } else {
            let app = launch(demo: true)
            XCTAssertTrue(app.staticTexts["Demo con datos de ejemplo — los cambios se borran solos."].waitForExistence(timeout: 10))
            remoteDemo = nil
        }
        if !resumeOnCellular {
            networkMarker("Turn Wi-Fi off in Settings, return to the app, and keep cellular data enabled.")
        }

        var cellularFailure: Error?
        do {
            try await publicContract(on: .cellular, stage: "cellular", monitor: monitor, timeout: .seconds(300))
            if let remoteDemo {
                remoteDemo.activate()
                try completeRemoteDiaryEntry(in: remoteDemo)
                try await publicContract(on: .cellular, stage: "cellular after diary cleanup", monitor: monitor, timeout: .seconds(5))
            }
        } catch {
            cellularFailure = error
            networkMarker("Cellular verification failed. Continue with Wi-Fi restoration.")
        }

        networkMarker("Restore the initial Wi-Fi setting, then return to the app.")
        try await publicContract(on: .wifi, stage: "restored Wi-Fi", monitor: monitor, timeout: .seconds(300))
        if let cellularFailure { throw cellularFailure }
        #endif
    }

    @objc
    @MainActor
    func testManualOfflineDragInRemoteDemo() async throws {
        guard ProcessInfo.processInfo.environment["NUTRI_TEST_REAL_OFFLINE_DRAG"] == "1" else {
            throw XCTSkip("Requires the isolated Release QA demo, an operator and a USB data connection.")
        }
        #if targetEnvironment(simulator)
        throw XCTSkip("Requires a physical iPhone.")
        #else
        let monitor = NWPathMonitor()
        monitor.start(queue: DispatchQueue(label: "nutri.qa.offline-drag-path"))
        defer { monitor.cancel() }

        let grams = 173
        let source = "Desayuno"
        let destination = "Comida"
        let app = try launchRemoteDiary(allowDemoLogin: false)
        let sync = remoteDiarySync(in: app)
        try await publicContract(on: .wifi, stage: "offline drag: initial Wi-Fi", monitor: monitor, timeout: .seconds(20))
        guard sync.waitForNonExistence(timeout: 10) else {
            throw NetworkProbeFailure("Offline drag requires an empty queue at the start")
        }
        // Warm the real diary and the offline catalog without registering anything.
        try prepareRemoteDiaryEditor(in: app, grams: grams, meal: source)
        app.buttons["sheet.close"].tap()
        guard app.textFields["entryEditor.amount"].waitForNonExistence(timeout: 10) else {
            throw NetworkProbeFailure("Could not close the draft before cutting the network")
        }
        networkMarker("Offline drag: enable Airplane Mode, turn Wi-Fi off in Settings, and return to Nutri QA. Waiting up to 5 minutes.")

        var offlineFailure: Error?
        var entryID: String?
        var nutrients: String?
        do {
            let clock = ContinuousClock()
            let deadline = clock.now + .seconds(300)
            while monitor.currentPath.status != .unsatisfied {
                guard clock.now < deadline else { throw NetworkProbeFailure("Offline drag: iPhone still has a network path") }
                try await Task.sleep(for: .milliseconds(250))
            }
            app.activate()
            let disconnected = app.buttons.matching(NSPredicate(format: "label BEGINSWITH %@", "Sin conexión")).firstMatch
            guard disconnected.waitForExistence(timeout: 15) else {
                throw NetworkProbeFailure("Offline drag: Nutri did not report the network loss")
            }
            try prepareRemoteDiaryEditor(in: app, grams: grams, meal: source)
            guard monitor.currentPath.status == .unsatisfied else {
                throw NetworkProbeFailure("Offline drag: the network came back before saving the new entry")
            }
            let id = try saveRemoteDiaryEntry(in: app, grams: grams, meal: source)
            entryID = id
            let row = app.buttons[id]
            guard row.value as? String == "Pendiente de sincronizar" else {
                throw NetworkProbeFailure("Offline drag: the new entry must show the pending state")
            }
            nutrients = row.label
            let uuid = id.dropFirst("today.intake.".count)
            networkMarker("Offline drag pending UUID \(uuid). Quantity \(grams) g. NWPath unsatisfied.")
            try assertRemoteMeal(source, contains: row, in: app)
            try moveRemoteDiaryEntry(row, to: destination, in: app)
            try assertRemoteMeal(destination, contains: row, in: app)

            app.terminate()
            app.launch()
            guard disconnected.waitForExistence(timeout: 15), monitor.currentPath.status == .unsatisfied,
                  row.waitForExistence(timeout: 15), row.value as? String == "Pendiente de sincronizar",
                  row.label == nutrients, remoteDiaryRows(in: app, grams: grams).count == 1 else {
                throw NetworkProbeFailure("Offline drag: UUID, nutrients or pending state changed after reopening offline")
            }
            try assertRemoteMeal(destination, contains: row, in: app)
            networkMarker("Offline drag: same pending UUID and quantity in \(destination) after offline reopening.")
        } catch {
            offlineFailure = error
            networkMarker("Offline drag failed before restoration: \(error.localizedDescription)")
        }

        networkMarker("Offline drag: restore Airplane Mode and Wi-Fi to their initial settings. Waiting up to 5 minutes.")
        try await publicContract(on: .wifi, stage: "offline drag: restored Wi-Fi", monitor: monitor, timeout: .seconds(300))
        app.activate()
        if let entryID {
            let uuid = entryID.dropFirst("today.intake.".count)
            let row = app.buttons[entryID]
            guard row.waitForExistence(timeout: 15), sync.waitForNonExistence(timeout: 30) else {
                throw NetworkProbeFailure("Offline drag: the fixture did not finish syncing after restoration (\(entryID))")
            }
            var readbackFailure: Error?
            if offlineFailure == nil {
                do {
                    try reopenRemoteDiary(in: app)
                    guard row.waitForExistence(timeout: 15), row.label == nutrients,
                          row.value as? String != "Pendiente de sincronizar",
                          remoteDiaryRows(in: app, grams: grams).count == 1, sync.waitForNonExistence(timeout: 10) else {
                        throw NetworkProbeFailure("Offline drag: expected one confirmed entry with its original UUID and nutrients")
                    }
                    try assertRemoteMeal(destination, contains: row, in: app)
                    networkMarker("Offline drag synced UUID \(uuid). Quantity \(grams) g. Meal \(destination). Queue empty.")
                    if ProcessInfo.processInfo.environment["NUTRI_TEST_OBSERVE_SYNCED_ROW"] == "1" {
                        networkMarker("Offline drag: 30 seconds for server readback before fixture cleanup.")
                        try await Task.sleep(for: .seconds(30))
                    }
                } catch { readbackFailure = error }
            }
            try deleteRemoteDiaryFixture(row, grams: grams, in: app)
            networkMarker("Offline drag deleted UUID \(uuid). No matching entries after reopening. Queue empty.")
            if let readbackFailure { throw readbackFailure }
        }
        if let offlineFailure { throw offlineFailure }
        #endif
    }

    @objc
    @MainActor
    func testManualOfflineDragReadbackAndCleanup() async throws {
        guard let requestedUUID = ProcessInfo.processInfo.environment["NUTRI_TEST_OFFLINE_DRAG_READBACK_UUID"] else {
            throw XCTSkip("Requires the known UUID of the isolated offline drag fixture.")
        }
        let uuid = try XCTUnwrap(UUID(uuidString: requestedUUID)).uuidString.lowercased()
        let monitor = NWPathMonitor()
        monitor.start(queue: DispatchQueue(label: "nutri.qa.offline-drag-readback-path"))
        defer { monitor.cancel() }
        try await publicContract(on: .wifi, stage: "offline drag readback: Wi-Fi", monitor: monitor, timeout: .seconds(20))

        let app = try launchRemoteDiary(allowDemoLogin: false)
        let grams = 173
        let identifier = "today.intake.\(uuid)"
        let row = app.buttons[identifier]
        let matches = remoteDiaryRows(in: app, grams: grams)
        guard row.waitForExistence(timeout: 15), app.buttons["today.date"].value as? String == "Hoy",
              matches.count == 1, matches.firstMatch.identifier == identifier,
              row.value as? String != "Pendiente de sincronizar", remoteDiarySync(in: app).waitForNonExistence(timeout: 15) else {
            throw NetworkProbeFailure("Offline drag readback: exact confirmed fixture unavailable on today's demo diary")
        }
        try assertRemoteMeal("Comida", contains: row, in: app)
        networkMarker("Offline drag readback confirmed UUID \(uuid). Quantity \(grams) g. Meal Comida. Queue empty.")
        try deleteRemoteDiaryFixture(row, grams: grams, in: app)
        networkMarker("Offline drag deleted UUID \(uuid). No matching entries after reopening. Queue empty.")
    }

    @MainActor
    private func prepareRemoteDiaryEntry() throws -> XCUIApplication {
        let app = try launchRemoteDiary(allowDemoLogin: true)
        try prepareRemoteDiaryEditor(in: app, grams: 137)
        networkMarker("Remote demo: 137 g diary editor ready; no entry saved yet.")
        return app
    }

    @MainActor
    private func launchRemoteDiary(allowDemoLogin: Bool) throws -> XCUIApplication {
        let app = XCUIApplication(bundleIdentifier: "com.vryahn.nutri.iphone.auditqa")
        app.launchArguments = ["-AppleLanguages", "(es)", "-AppleLocale", "es_MX", "-nutri.loginLanguage", "es"]
        app.launch()
        let demo = app.buttons["login.demo"]
        if demo.waitForExistence(timeout: 3) {
            guard allowDemoLogin, demo.isHittable else { throw NetworkProbeFailure("Remote diary: existing anonymous demo session unavailable") }
            demo.tap()
        }
        let banner = app.staticTexts["Demo con datos de ejemplo — los cambios se borran solos."]
        let add = app.buttons["today.add"]
        guard banner.waitForExistence(timeout: 25), add.waitForExistence(timeout: 10) else {
            throw NetworkProbeFailure("Remote diary: anonymous demo not confirmed")
        }
        return app
    }

    @MainActor
    private func prepareRemoteDiaryEditor(in app: XCUIApplication, grams: Int, meal: String? = nil) throws {
        guard remoteDiaryRows(in: app, grams: grams).count == 0 else {
            throw NetworkProbeFailure("Remote diary: the fixture amount already exists")
        }
        let add = app.buttons[meal.map { "Añadir a " + $0 } ?? "today.add"]
        try revealRemoteDiaryControl(add, in: app)
        add.tap()
        let search = app.textFields["entryEditor.search"]
        guard search.waitForExistence(timeout: 10), search.isHittable else {
            throw NetworkProbeFailure("Remote diary: search unavailable")
        }
        search.tap()
        search.typeText("Yogur natural")
        let food = app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH %@ AND label == %@",
            "entryEditor.choice.f:", "Yogur natural")).firstMatch
        guard food.waitForExistence(timeout: 20), food.isHittable else {
            throw NetworkProbeFailure("Remote diary: seeded yogurt unavailable")
        }
        food.tap()
        let amount = app.textFields["entryEditor.amount"]
        guard amount.waitForExistence(timeout: 10), amount.isHittable else {
            throw NetworkProbeFailure("Remote diary: quantity editor unavailable")
        }
        amount.tap()
        let keyboard = app.keyboards.firstMatch
        guard keyboard.keys["1"].waitForExistence(timeout: 5) else {
            throw NetworkProbeFailure("Remote diary: numeric keyboard unavailable")
        }
        for digit in String(grams) { keyboard.keys[String(digit)].tap() }
        let done = app.buttons["keyboard.done"]
        if done.isHittable { done.tap() }
    }

    @MainActor
    private func saveRemoteDiaryEntry(in app: XCUIApplication, grams: Int, meal: String? = nil) throws -> String {
        let amount = app.textFields["entryEditor.amount"]
        let save = app.buttons["entryEditor.save"]
        guard amount.waitForExistence(timeout: 10), amount.value as? String == String(grams), save.isHittable, save.isEnabled else {
            throw NetworkProbeFailure("Remote diary: editor or quantity did not survive the interface change")
        }
        save.tap()
        if let meal {
            let collapsed = app.buttons["Expandir " + meal]
            if collapsed.exists {
                try revealRemoteDiaryControl(collapsed, in: app)
                collapsed.tap()
            }
        }
        let rows = remoteDiaryRows(in: app, grams: grams)
        let newRow = rows.firstMatch
        guard newRow.waitForExistence(timeout: 20), rows.count == 1,
              UUID(uuidString: String(newRow.identifier.dropFirst("today.intake.".count))) != nil else {
            throw NetworkProbeFailure("Remote diary: expected a single independent entry after save")
        }
        return newRow.identifier
    }

    @MainActor
    private func completeRemoteDiaryEntry(in app: XCUIApplication) throws {
        let grams = 137
        let entryID = try saveRemoteDiaryEntry(in: app, grams: grams)
        let rows = remoteDiaryRows(in: app, grams: grams)
        let row = app.buttons[entryID]
        let sync = remoteDiarySync(in: app)
        let confirmed = XCTNSPredicateExpectation(predicate: NSPredicate(format: "value != %@", "Pendiente de sincronizar"), object: row)
        guard XCTWaiter.wait(for: [confirmed], timeout: 25) == .completed, sync.waitForNonExistence(timeout: 20) else {
            throw NetworkProbeFailure("Remote diary: cellular write remained pending")
        }
        try reopenRemoteDiary(in: app)
        guard row.waitForExistence(timeout: 10), rows.count == 1, sync.waitForNonExistence(timeout: 10) else {
            throw NetworkProbeFailure("Remote diary: reopened entry did not retain its unique identifier")
        }
        networkMarker("Remote demo: saved on cellular; same unique identifier after reopening; pending indicator cleared.")
        try deleteRemoteDiaryFixture(row, grams: grams, in: app)
        networkMarker("Remote demo: fixture deleted on cellular; zero matching entries and no pending indicator after reopening.")
    }

    @MainActor
    private func deleteRemoteDiaryFixture(_ row: XCUIElement, grams: Int, in app: XCUIApplication) throws {
        try revealRemoteDiaryControl(row, in: app)
        row.tap()
        let delete = app.buttons["Borrar"]
        guard delete.waitForExistence(timeout: 10), delete.isHittable else {
            throw NetworkProbeFailure("Remote diary: fixture delete unavailable")
        }
        delete.tap()
        let sync = remoteDiarySync(in: app)
        guard row.waitForNonExistence(timeout: 15), sync.waitForNonExistence(timeout: 20) else {
            throw NetworkProbeFailure("Remote diary: fixture deletion did not finish syncing")
        }
        try reopenRemoteDiary(in: app)
        guard !row.exists, remoteDiaryRows(in: app, grams: grams).count == 0, sync.waitForNonExistence(timeout: 10) else {
            throw NetworkProbeFailure("Remote diary: fixture still present after reopening")
        }
    }

    @MainActor
    private func moveRemoteDiaryEntry(_ row: XCUIElement, to meal: String, in app: XCUIApplication) throws {
        let target = app.buttons["Contraer " + meal]
        let collapsed = app.buttons["Expandir " + meal]
        if collapsed.exists {
            try revealRemoteDiaryControl(collapsed, in: app)
            collapsed.tap()
        }
        try revealRemoteDiaryControl(row, in: app)
        try revealRemoteDiaryControl(target, in: app)
        guard row.isHittable else { throw NetworkProbeFailure("Offline drag: source and destination are not visible together") }
        let previousTotal = target.value as? String ?? ""
        row.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5))
            .press(forDuration: 1, thenDragTo: target.coordinate(withNormalizedOffset: CGVector(dx: 0.55, dy: 0.5)),
                   withVelocity: .slow, thenHoldForDuration: 0.7)
        let changed = XCTNSPredicateExpectation(predicate: NSPredicate(format: "value != %@", previousTotal), object: target)
        guard XCTWaiter.wait(for: [changed], timeout: 10) == .completed else {
            throw NetworkProbeFailure("Offline drag did not change the destination meal total")
        }
    }

    @MainActor
    private func assertRemoteMeal(_ meal: String, contains row: XCUIElement, in app: XCUIApplication) throws {
        let expanded = app.buttons["Contraer " + meal]
        try revealRemoteDiaryControl(expanded, in: app)
        guard row.waitForExistence(timeout: 10) else {
            throw NetworkProbeFailure("Offline drag: entry missing before checking \(meal)")
        }
        expanded.tap()
        let moved = row.waitForNonExistence(timeout: 5)
        let collapsed = app.buttons["Expandir " + meal]
        try revealRemoteDiaryControl(collapsed, in: app)
        collapsed.tap()
        guard moved, row.waitForExistence(timeout: 10) else {
            throw NetworkProbeFailure("Offline drag: entry is outside \(meal)")
        }
    }

    @MainActor
    private func revealRemoteDiaryControl(_ control: XCUIElement, in app: XCUIApplication) throws {
        let scroll = app.scrollViews.firstMatch
        for _ in 0..<10 where !control.isHittable {
            let viewport = scroll.frame.intersection(app.frame)
            guard viewport.height > 100, !viewport.isNull else { break }
            let top = viewport.minY + 55
            let bottom = min(viewport.maxY - 68, app.frame.maxY - 135)
            guard bottom > top + 50 else { break }
            let targetAbove = control.exists && control.frame.midY < top
            let startY = targetAbove ? top : bottom
            let delta = min(180, (bottom - top) * 0.75)
            let origin = app.coordinate(withNormalizedOffset: .zero)
            let x = viewport.maxX - app.frame.minX - 15
            let from = origin.withOffset(CGVector(dx: x, dy: startY - app.frame.minY))
            let to = from.withOffset(CGVector(dx: 0, dy: targetAbove ? delta : -delta))
            from.press(forDuration: 0.05, thenDragTo: to, withVelocity: .slow, thenHoldForDuration: 0.1)
        }
        guard control.isHittable else {
            throw NetworkProbeFailure("Remote diary: could not reveal a required control")
        }
    }

    @MainActor
    private func remoteDiarySync(in app: XCUIApplication) -> XCUIElement {
        app.buttons.matching(NSPredicate(format: "label BEGINSWITH %@ OR label BEGINSWITH %@",
            "Sincronizando", "Sin conexión")).firstMatch
    }

    @MainActor
    private func remoteDiaryRows(in app: XCUIApplication, grams: Int) -> XCUIElementQuery {
        app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH %@ AND label CONTAINS %@ AND label CONTAINS %@",
            "today.intake.", "Yogur natural", "\(grams) g"))
    }

    @MainActor
    private func reopenRemoteDiary(in app: XCUIApplication) throws {
        app.terminate()
        app.launch()
        let banner = app.staticTexts["Demo con datos de ejemplo — los cambios se borran solos."]
        guard banner.waitForExistence(timeout: 15), app.buttons["Añadir a Desayuno"].waitForExistence(timeout: 15) else {
            throw NetworkProbeFailure("Remote diary: demo and meal sections unavailable after reopening")
        }
    }

    @MainActor
    private func publicContract(on interface: NWInterface.InterfaceType, stage: String,
                                monitor: NWPathMonitor, timeout: Duration) async throws {
        let cellular = interface == .cellular
        let clock = ContinuousClock()
        let deadline = clock.now + timeout
        while true {
            let path = monitor.currentPath
            if path.status == .satisfied, path.usesInterfaceType(interface), !path.usesInterfaceType(.wiredEthernet),
               !cellular || !path.usesInterfaceType(.wifi) { break }
            guard clock.now < deadline else { throw NetworkProbeFailure("\(stage): expected NWPath unavailable") }
            try await Task.sleep(for: .milliseconds(250))
        }

        let config = URLSessionConfiguration.ephemeral
        config.httpCookieStorage = nil
        config.httpShouldSetCookies = false
        config.urlCredentialStorage = nil
        config.urlCache = nil
        config.requestCachePolicy = .reloadIgnoringLocalCacheData
        config.timeoutIntervalForResource = 15
        config.allowsCellularAccess = cellular
        config.multipathServiceType = .none
        let observer = NetworkProbeMetrics()
        let session = URLSession(configuration: config, delegate: observer, delegateQueue: nil)
        defer { session.invalidateAndCancel() }

        let endpoint = URL(string: "https://nutri.vryahn.com/native-contract.json")!
        let response: (Data, URLResponse)
        do {
            response = try await session.data(from: endpoint)
        } catch let error as URLError {
            throw NetworkProbeFailure("\(stage): GET failed (URL error \(error.code.rawValue))")
        } catch {
            throw NetworkProbeFailure("\(stage): GET failed")
        }
        guard (response.1 as? HTTPURLResponse)?.statusCode == 200,
              let payload = try? JSONDecoder().decode(NetworkProbeContract.self, from: response.0),
              !payload.contract.isEmpty else { throw NetworkProbeFailure("\(stage): missing HTTP 200 or contract") }

        let metricDeadline = clock.now + .seconds(5)
        while observer.usedCellular == nil, clock.now < metricDeadline {
            try await Task.sleep(for: .milliseconds(50))
        }
        guard observer.usedCellular == cellular else {
            throw NetworkProbeFailure("\(stage): request metrics did not confirm the expected transport")
        }
        networkMarker("\(stage): NWPath satisfied; HTTP 200; uncached request usedCellular=\(cellular)")
    }

    private func networkMarker(_ message: String) {
        Logger(subsystem: "com.vryahn.nutri.qa", category: "real-network").notice("\(message, privacy: .public)")
        FileHandle.standardError.write(Data("NUTRI NETWORK QA | \(message)\n".utf8))
    }
}

private struct NetworkProbeContract: Decodable {
    let contract: String
}

private struct NetworkProbeFailure: LocalizedError {
    let errorDescription: String?

    init(_ description: String) { errorDescription = description }
}

private final class NetworkProbeMetrics: NSObject, URLSessionTaskDelegate, @unchecked Sendable {
    private let lock = NSLock()
    private var cellular: Bool?

    var usedCellular: Bool? { lock.withLock { cellular } }

    func urlSession(_ session: URLSession, task: URLSessionTask, didFinishCollecting metrics: URLSessionTaskMetrics) {
        let networkLoads = metrics.transactionMetrics.filter { $0.resourceFetchType == .networkLoad }
        guard networkLoads.count == 1, let transaction = networkLoads.first else { return }
        lock.withLock { cellular = transaction.isCellular }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }
}
