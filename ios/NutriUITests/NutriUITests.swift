import XCTest

final class NutriUITests: XCTestCase {
    override func setUpWithError() throws {
        continueAfterFailure = false
    }

    @MainActor
    func testSignedOutLaunchAndLocalValidation() {
        let app = launch()
        let email = app.textFields["login.email"]
        let password = app.secureTextFields["login.password"]
        let submit = app.buttons["login.submit"]
        XCTAssertTrue(email.waitForExistence(timeout: 10))
        capture("01 Login")
        XCTAssertTrue(password.isHittable, app.debugDescription)
        XCTAssertTrue(submit.isHittable)
        XCTAssertTrue(app.buttons["login.demo"].isHittable)

        submit.tap()
        XCTAssertTrue(app.staticTexts["Email o contraseña incorrectos."].waitForExistence(timeout: 5))
        XCTAssertFalse(dock(in: app).buttons["module.today"].exists)
    }

    @MainActor
    func testLocalDemoNavigationAndWaterSettings() {
        let app = launch(demo: true)
        let today = dock(in: app).buttons["module.today"]
        XCTAssertTrue(today.waitForExistence(timeout: 10))
        XCTAssertTrue(today.isSelected)
        XCTAssertTrue(app.staticTexts["Demo con datos de ejemplo — los cambios se borran solos."].exists)
        capture("02 Hoy")

        for (number, title, heading) in [
            ("03", "Alimentos", "Alimentos"),
            ("04", "Recetas", "Recetas"),
            ("05", "Objetivos", "Objetivos"),
            ("06", "Progreso", "Dashboard"),
            ("07", "Progreso", "Medidas del día"),
        ] {
            let tab = dock(in: app).buttons[title]
            XCTAssertTrue(tab.isHittable)
            if title == "Progreso" {
                openProgress(heading == "Dashboard" ? "Dashboard" : "Medidas", in: app)
            } else {
                tab.tap()
            }
            if title == "Alimentos" {
                XCTAssertTrue(app.textFields["foods.search"].waitForExistence(timeout: 10))
            } else {
                XCTAssertTrue(app.scrollViews.firstMatch.staticTexts[heading].firstMatch.waitForExistence(timeout: 10), heading)
            }
            XCTAssertTrue(tab.isSelected)
            XCTAssertFalse(today.isSelected)
            capture("\(number) \(heading)")
        }

        today.tap()
        XCTAssertTrue(today.isSelected)
        openWater(in: app)
        app.buttons["today.waterSettings"].tap()
        let size = app.textFields["today.waterSize"]
        XCTAssertTrue(size.waitForExistence(timeout: 5))
        XCTAssertEqual(size.value as? String, "350")
        capture("08 Ajustes de agua")
        app.buttons["today.waterSave"].tap()
        XCTAssertTrue(size.waitForNonExistence(timeout: 5))
        app.buttons["sheet.close"].tap()
        XCTAssertTrue(today.isSelected)
    }

    @MainActor
    func testNativeDockKeepsAllDestinationsAndRealAction() throws {
        guard #available(iOS 27, *) else { throw XCTSkip("Native selection probe requires iOS 27.") }
        let app = launch(demo: true, longJournal: true)
        let today = app.tabBars.buttons["Hoy"].firstMatch
        XCTAssertTrue(today.waitForExistence(timeout: 10), app.debugDescription)
        capture("Nativo cinco pestañas más acción")
        let selected = app.tabBars.buttons["Progreso"].firstMatch
        let add = app.buttons["today.add"]
        for title in ["Hoy", "Alimentos", "Recetas", "Objetivos", "Progreso"] {
            XCTAssertTrue(app.tabBars.buttons[title].firstMatch.isHittable, title + app.debugDescription)
        }
        XCTAssertTrue(add.isHittable, app.debugDescription)
        XCTAssertEqual(today.frame.midY, add.frame.midY, accuracy: 2)
        XCTAssertEqual(selected.frame.midY, add.frame.midY, accuracy: 2)
        XCTAssertLessThanOrEqual(selected.frame.maxX, add.frame.minX)
        XCTAssertFalse(app.tabBars.buttons["Más"].exists)
        XCTAssertEqual(app.tabBars.count, 1)
        XCTAssertEqual(app.tabBars.buttons.count, 5)
        selected.tap()
        XCTAssertTrue(app.segmentedControls.buttons["Dashboard"].waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertTrue(selected.isSelected, app.debugDescription)
        capture("Nativo selección Progreso")
        today.tap()
        let addContext = app.buttons["today.add"]
        addContext.tap()
        XCTAssertTrue(app.textFields["entryEditor.search"].waitForExistence(timeout: 5), app.debugDescription)
        app.buttons["sheet.close"].tap()
        XCTAssertTrue(today.isSelected, app.debugDescription)
        app.scrollViews.firstMatch.swipeUp(velocity: .slow)
        for title in ["Hoy", "Alimentos", "Recetas", "Objetivos", "Progreso"] {
            XCTAssertTrue(app.tabBars.buttons[title].firstMatch.isHittable, title + app.debugDescription)
        }
        XCTAssertTrue(add.isHittable, app.debugDescription)
        capture("Barra nativa al desplazar Hoy")
    }

    @MainActor
    func testContextDockStaysReachableWhileScrollingAndClearsLastIntake() {
        let app = launch(demo: true, longJournal: true)
        let dock = dock(in: app)
        let add = dock.buttons["today.add"]
        let today = dock.buttons["module.today"]
        let journal = app.scrollViews.firstMatch
        XCTAssertTrue(add.waitForExistence(timeout: 10), app.debugDescription)
        let identifiers = ["module.today", "module.foods", "module.recipes", "module.targets",
                           "module.dashboard", "today.add"]
        for id in identifiers {
            let button = dock.buttons[id]
            XCTAssertTrue(button.isHittable, app.debugDescription)
            XCTAssertGreaterThanOrEqual(button.frame.width, 44)
            XCTAssertGreaterThanOrEqual(button.frame.height, 44)
            XCTAssertEqual(button.frame.midY, add.frame.midY, accuracy: 2)
        }
        capture("Barra contextual al abrir Hoy")

        let last = journal.buttons["today.intake.00000000-0000-4000-8000-000000000605"]
        journal.swipeUp(velocity: .slow)
        for _ in 0..<3 where last.frame.maxY > add.frame.minY || !last.isHittable {
            journal.swipeUp(velocity: .slow)
        }
        XCTAssertTrue(last.isHittable, app.debugDescription)
        XCTAssertLessThanOrEqual(last.frame.maxY, add.frame.minY)
        for id in identifiers {
            XCTAssertTrue(dock.buttons[id].isHittable, app.debugDescription)
        }
        capture("Barra contextual al final de Hoy")

        for _ in 0..<4 where !app.buttons["Día anterior"].isHittable {
            journal.swipeDown(velocity: .slow)
        }

        let previous = app.buttons["Día anterior"]
        XCTAssertTrue(previous.isHittable, app.debugDescription)
        previous.tap()
        let date = app.buttons["today.date"]
        XCTAssertNotEqual(date.value as? String, "Hoy")
        let selectedDay = date.value as? String
        add.tap()
        XCTAssertTrue(app.textFields["entryEditor.search"].waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertFalse(today.isHittable)
        app.buttons["sheet.close"].tap()
        XCTAssertEqual(date.value as? String, selectedDay)
    }

    @MainActor
    func testContextDockRoutesToExistingEditors() {
        let app = launch(demo: true)
        let add = dock(in: app).buttons["context.add"]

        selectTab("foods", in: app)
        XCTAssertEqual(add.label, "Nuevo alimento")
        add.tap()
        XCTAssertTrue(app.staticTexts["Nuevo alimento"].waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertFalse(add.isEnabled)

        selectTab("recipes", in: app)
        XCTAssertEqual(add.label, "Nueva receta")
        add.tap()
        XCTAssertTrue(app.staticTexts["Nueva receta"].waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertFalse(add.isEnabled)

        selectTab("targets", in: app)
        XCTAssertEqual(add.label, "Programar fase")
        XCTAssertTrue(app.buttons["+ Programar"].waitForExistence(timeout: 5), app.debugDescription)
        add.tap()
        let phaseName = app.textFields["Nombre de fase"]
        XCTAssertTrue(phaseName.waitForExistence(timeout: 5), app.debugDescription)
        app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.12)).tap()
        XCTAssertTrue(phaseName.waitForNonExistence(timeout: 5), app.debugDescription)

        openProgress("Dashboard", in: app)
        XCTAssertEqual(add.label, "Nueva gráfica")
        add.tap()
        XCTAssertTrue(app.buttons["Guardar gráfica"].waitForExistence(timeout: 5), app.debugDescription)
        app.buttons["sheet.close"].tap()

        openProgress("Medidas", in: app)
        let weight = app.textFields["body.metric.peso_kg"]
        XCTAssertTrue(weight.waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertEqual(add.label, "Registrar medida")
        app.scrollViews.firstMatch.swipeUp(velocity: .slow)
        add.tap()
        XCTAssertTrue(app.keyboards.firstMatch.waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertTrue(weight.isHittable, app.debugDescription)
        XCTAssertTrue(add.waitForNonExistence(timeout: 5), app.debugDescription)
        app.buttons["keyboard.done"].tap()
        XCTAssertTrue(add.waitForExistence(timeout: 5), app.debugDescription)
    }

    @MainActor
    func testLocalDemoLightTheme() {
        let app = launch(demo: true, theme: "light")
        let today = dock(in: app).buttons["module.today"]
        XCTAssertTrue(today.waitForExistence(timeout: 10))
        XCTAssertTrue(today.isSelected)
        capture("09 Hoy claro")
    }

    @MainActor
    func testLocalDemoIntakeAllowsVerticalScroll() {
        let (app, intake) = launchDemoWithBreakfastIntake(longJournal: true)
        for offset in [CGFloat(-115), 115] {
            XCTAssertTrue(intake.isHittable, app.debugDescription)
            let initialY = intake.frame.minY
            let start = intake.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5))
            start.press(forDuration: 0, thenDragTo: start.withOffset(CGVector(dx: 0, dy: offset)),
                        withVelocity: .slow, thenHoldForDuration: 0)
            XCTAssertFalse(app.buttons["Guardar"].exists)
            XCTAssertFalse(app.buttons["Deshacer"].exists)
            XCTAssertTrue(intake.exists, app.debugDescription)
            XCTAssertGreaterThan((offset < 0 ? -1 : 1) * (intake.frame.minY - initialY), 16, app.debugDescription)
            if offset < 0 { capture("Pestañas al desplazar bitácora") }
        }
    }

    @MainActor
    func testLocalDemoIntakeShortSwipesPreserveEditTap() {
        let (app, intake) = launchDemoWithBreakfastIntake()
        let undo = app.buttons["Deshacer"]
        let save = app.buttons["Guardar"]
        let initialX = intake.frame.minX
        let center = intake.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5))
        for (name, distance, duration, velocity) in [
            ("10 Arrastre corto rápido", CGFloat(24), 0.03, XCUIGestureVelocity.default),
            ("11 Arrastre corto lento", 48, 0.08, .slow)
        ] {
            let end = center.withOffset(CGVector(dx: -distance, dy: 0))
            center.press(forDuration: duration, thenDragTo: end, withVelocity: velocity, thenHoldForDuration: 0)
            capture(name)
            XCTAssertFalse(save.exists, "\(name) abrió el editor")
            XCTAssertFalse(undo.exists, "\(name) borró el registro")
            XCTAssertTrue(intake.isHittable, app.debugDescription)
            XCTAssertEqual(intake.frame.minX, initialX, accuracy: 1)
        }
        intake.tap()
        XCTAssertTrue(save.waitForExistence(timeout: 5), app.debugDescription)
        capture("12 Editor desde el registro")
    }

    @MainActor
    func testLocalDemoIntakeSwipeDeleteAndUndo() {
        let (app, intake) = launchDemoWithBreakfastIntake()
        let undo = app.buttons["Deshacer"]
        intake.swipeLeft()
        let undoAppeared = undo.waitForExistence(timeout: 3)
        let intakeDisappeared = !intake.exists
        if !undoAppeared || !intakeDisappeared { capture("13 Swipe completo") }
        XCTAssertTrue(undoAppeared, app.debugDescription)
        XCTAssertTrue(intakeDisappeared, app.debugDescription)
        undo.tap()

        let restored = intake
        XCTAssertTrue(restored.waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertTrue(restored.label.contains("215 g"), restored.label)
        reveal(restored, in: app)
        capture("13 Registro recuperado")
    }

    @MainActor
    func testCatalogSwipesRespectOwnershipAndKeepEditTap() {
        let app = launch(demo: true)
        let foods = dock(in: app).buttons["module.foods"]
        XCTAssertTrue(foods.waitForExistence(timeout: 10))
        foods.tap()
        let oats = app.buttons["foods.card.00000000-0000-4000-8000-000000000011"]
        reveal(oats, in: app)
        oats.swipeLeft()
        XCTAssertTrue(oats.isHittable, app.debugDescription)
        XCTAssertFalse(app.buttons["Deshacer"].exists)
        XCTAssertFalse(app.staticTexts["Editar alimento"].exists)

        let yogurt = app.buttons["foods.card.00000000-0000-4000-8000-000000000012"]
        reveal(yogurt, in: app)
        let start = yogurt.coordinate(withNormalizedOffset: CGVector(dx: 0.6, dy: 0.5))
        start.press(forDuration: 0.08, thenDragTo: start.withOffset(CGVector(dx: -48, dy: 1)),
                    withVelocity: .slow, thenHoldForDuration: 0)
        XCTAssertFalse(app.buttons["Deshacer"].exists)
        XCTAssertFalse(app.staticTexts["Editar alimento"].exists)
        XCTAssertTrue(yogurt.isHittable)
        yogurt.tap()
        XCTAssertTrue(app.staticTexts["Editar alimento"].waitForExistence(timeout: 5), app.debugDescription)
    }

    @MainActor
    private func waitUntilHittable(_ element: XCUIElement) {
        let hittable = XCTNSPredicateExpectation(predicate: NSPredicate(format: "hittable == YES"), object: element)
        XCTAssertEqual(XCTWaiter.wait(for: [hittable], timeout: 5), .completed, element.description)
    }

    @MainActor
    func testLocalDemoPopulatedTodayShowsJournalAndOpensDetails() {
        let app = launch(demo: true)
        let intake = app.buttons.matching(NSPredicate(
            format: "identifier BEGINSWITH %@ AND label CONTAINS %@", "today.intake.", "Avena con yogur"
        )).firstMatch
        let summary = app.buttons["today.summary"]
        let water = app.buttons["today.waterTotal"]
        let quickGlass = app.buttons["today.waterAddGlass"]
        let add = app.buttons["today.add"]
        XCTAssertTrue(intake.waitForExistence(timeout: 10), app.debugDescription)
        XCTAssertTrue(intake.isHittable, app.debugDescription)
        XCTAssertTrue(summary.isHittable)
        XCTAssertTrue(summary.label.contains("Energía"), summary.label)
        for component in ["Sodio", "Potasio", "1500–2300 mg"] {
            XCTAssertTrue(summary.label.localizedCaseInsensitiveContains(component), summary.label)
        }
        XCTAssertFalse(summary.label.localizedCaseInsensitiveContains("Cobertura incompleta"), summary.label)
        XCTAssertFalse(summary.label.components(separatedBy: ", ").contains("Parcial"), summary.label)
        XCTAssertTrue(intake.label.contains("kcal"), intake.label)
        XCTAssertFalse(app.buttons["Opciones de registro"].exists)
        XCTAssertTrue(water.isHittable)
        XCTAssertTrue(quickGlass.isHittable)
        XCTAssertTrue(add.isHittable)
        capture("Hoy con primer registro visible")

        let customize = app.buttons["Personalizar resumen"]
        let settingsClose = app.buttons["today.summary.settings.close"]
        let detailClose = app.buttons["today.summary.close"]
        for cycle in 1...10 {
            summary.tap()
            XCTAssertTrue(customize.waitForExistence(timeout: 5), "Details, cycle \(cycle)")
            customize.tap()
            XCTAssertTrue(settingsClose.waitForExistence(timeout: 5), "Settings, cycle \(cycle)")
            settingsClose.tap()
            XCTAssertTrue(settingsClose.waitForNonExistence(timeout: 5))
            waitUntilHittable(detailClose)
            detailClose.tap()
            XCTAssertTrue(detailClose.waitForNonExistence(timeout: 5))
            waitUntilHittable(summary)
        }

        let previous = water.value as? String
        XCTAssertNotNil(previous)
        quickGlass.tap()
        let changedTotal = NSPredicate(format: "value != %@", previous ?? "")
        XCTAssertEqual(XCTWaiter.wait(for: [XCTNSPredicateExpectation(predicate: changedTotal, object: water)], timeout: 5),
                       .completed, app.debugDescription)
        openWater(in: app)
        let remove = app.buttons["today.waterRemoveLast"]
        XCTAssertTrue(remove.isHittable, app.debugDescription)
        remove.tap()
        let undo = app.buttons["Deshacer"]
        XCTAssertTrue(undo.waitForExistence(timeout: 3), app.debugDescription)
        undo.tap()
        app.buttons["sheet.close"].tap()
        XCTAssertNotEqual(water.value as? String, previous)
        let raspberries = app.buttons["today.intake.00000000-0000-4000-8000-000000000101"]
        reveal(raspberries, in: app)
        XCTAssertTrue(raspberries.label.contains("0 mg"), raspberries.label)
    }

    @MainActor
    func testLocalDemoEntrySheetKeepsRegisterAndSaveAboveKeyboard() {
        let app = launch(demo: true)
        let add = app.buttons["today.add"]
        XCTAssertTrue(add.waitForExistence(timeout: 10))
        add.tap()
        let search = app.textFields["entryEditor.search"]
        XCTAssertTrue(search.waitForExistence(timeout: 5), app.debugDescription)
        search.tap()
        search.typeText("Yogur natural")
        let choice = app.buttons["Yogur natural"]
        XCTAssertTrue(choice.waitForExistence(timeout: 5), app.debugDescription)
        choice.tap()
        let amount = app.textFields["entryEditor.amount"]
        XCTAssertTrue(amount.waitForExistence(timeout: 5), app.debugDescription)
        app.buttons["Cancelar"].tap()
        XCTAssertTrue(amount.waitForNonExistence(timeout: 5), app.debugDescription)
        search.typeText("Yogur natural")
        XCTAssertTrue(choice.waitForExistence(timeout: 5), app.debugDescription)
        choice.tap()
        XCTAssertTrue(amount.waitForExistence(timeout: 5), app.debugDescription)
        let keyboard = app.keyboards.firstMatch
        XCTAssertTrue(keyboard.waitForNonExistence(timeout: 5), app.debugDescription)
        amount.tap()
        let decimal = keyboard.keys.matching(NSPredicate(format: "label IN %@", [".", ","])).firstMatch
        XCTAssertTrue(decimal.waitForExistence(timeout: 5), app.debugDescription)
        keyboard.keys["7"].tap()
        keyboard.keys["5"].tap()
        XCTAssertTrue(app.staticTexts["-1394 kcal"].waitForExistence(timeout: 5), app.debugDescription)
        let register = app.buttons["entryEditor.save"]
        assertEntryFooter("Registrar", keyboard: keyboard, in: app)
        capture("Registrar sobre el teclado")
        register.tap()
        XCTAssertTrue(amount.waitForNonExistence(timeout: 5), app.debugDescription)

        let logged = app.buttons.matching(NSPredicate(
            format: "identifier BEGINSWITH %@ AND label CONTAINS %@", "today.intake.", "Yogur natural"
        )).firstMatch
        XCTAssertTrue(logged.waitForExistence(timeout: 5), app.debugDescription)
        catalogReveal(logged, in: app)
        XCTAssertTrue(logged.label.contains("Potasio"), logged.label)
        XCTAssertTrue(logged.label.contains("Sin dato"), logged.label)
        logged.tap()
        XCTAssertTrue(app.buttons["Borrar"].isHittable, app.debugDescription)
        XCTAssertTrue(amount.waitForExistence(timeout: 5), app.debugDescription)
        amount.tap()
        XCTAssertTrue(decimal.waitForExistence(timeout: 5), app.debugDescription)
        app.buttons["keyboard.done"].tap()
        XCTAssertTrue(keyboard.waitForNonExistence(timeout: 5), app.debugDescription)
        amount.tap()
        XCTAssertTrue(decimal.waitForExistence(timeout: 5), app.debugDescription)
        assertEntryFooter("Guardar", keyboard: keyboard, in: app)
        capture("Guardar sobre el teclado")
        register.tap()
        XCTAssertTrue(amount.waitForNonExistence(timeout: 5), app.debugDescription)

        add.tap()
        XCTAssertTrue(search.waitForExistence(timeout: 5), app.debugDescription)
        let grabber = app.buttons["Tirador de la hoja"]
        XCTAssertTrue(grabber.waitForExistence(timeout: 5), app.debugDescription)
        grabber.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5))
            .press(forDuration: 0.05, thenDragTo: app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.85)))
        XCTAssertTrue(search.waitForNonExistence(timeout: 5), app.debugDescription)

        add.tap()
        XCTAssertTrue(search.waitForExistence(timeout: 5), app.debugDescription)
        app.buttons["sheet.close"].tap()
        XCTAssertTrue(search.waitForNonExistence(timeout: 5), app.debugDescription)
    }

    @MainActor
    func testEntryDraftConfirmsBeforeClosingOrDraggingSheet() {
        let app = launch(demo: true)
        let add = app.buttons["today.add"]
        XCTAssertTrue(add.waitForExistence(timeout: 10))
        add.tap()
        let search = app.textFields["entryEditor.search"]
        XCTAssertTrue(search.waitForExistence(timeout: 5))
        search.tap()
        search.typeText("Yogur natural")
        app.buttons["Yogur natural"].tap()
        let amount = app.textFields["entryEditor.amount"]
        XCTAssertTrue(amount.waitForExistence(timeout: 5))
        app.buttons["sheet.close"].tap()
        let confirm = app.alerts["¿Descartar los cambios sin guardar?"]
        XCTAssertTrue(confirm.waitForExistence(timeout: 5), app.debugDescription)
        confirm.buttons["Cancelar"].tap()
        XCTAssertTrue(amount.exists)

        let grabber = app.buttons["Tirador de la hoja"]
        XCTAssertTrue(grabber.waitForExistence(timeout: 5))
        grabber.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5))
            .press(forDuration: 0.05, thenDragTo: app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.85)))
        XCTAssertTrue(confirm.waitForExistence(timeout: 5), app.debugDescription)
        confirm.buttons["Descartar cambios"].tap()
        XCTAssertTrue(amount.waitForNonExistence(timeout: 5))
    }

    @MainActor
    func testLocalDemoJournalSearchRegistersRecipeFromCatalog() {
        let fixture = "--ios-ui-catalog"
        let warm = launch(demo: true, arguments: [fixture, "--ios-ui-catalog-reset"])
        let searchOnline = openJournalSearch(in: warm)
        searchOnline.typeText("AVENA INTEGRAL")
        let foodID = "entryEditor.choice.f:00000000-0000-4000-8000-000000000011"
        XCTAssertTrue(warm.buttons[foodID].waitForExistence(timeout: 5), warm.debugDescription)
        XCTAssertTrue(warm.buttons["entryEditor.searchMore"].exists, warm.debugDescription)
        XCTAssertTrue(warm.staticTexts["Cargando catálogo…"].waitForNonExistence(timeout: 5), warm.debugDescription)
        warm.terminate()

        let offline = "--ios-ui-catalog-offline"
        let app = launch(demo: true, arguments: [fixture, offline])
        let search = openJournalSearch(in: app)
        search.typeText("AVENA")
        let recipe = app.buttons["entryEditor.choice.r:00000000-0000-4000-8000-000000000021"]
        XCTAssertTrue(recipe.waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertTrue(app.buttons[foodID].exists, app.debugDescription)
        XCTAssertFalse(app.buttons["entryEditor.searchMore"].exists)
        catalogReveal(recipe, in: app, aboveKeyboard: true)
        XCTAssertTrue(recipe.isHittable, app.debugDescription)
        recipe.tap()

        let amount = app.textFields["entryEditor.amount"]
        XCTAssertTrue(amount.waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertEqual(search.value as? String, "Avena con yogur")
        XCTAssertFalse(app.staticTexts["Los nutrientes de esta receta aún no están disponibles."].exists)
        amount.tap()
        let keyboard = app.keyboards.firstMatch
        XCTAssertTrue(keyboard.waitForExistence(timeout: 5))
        for digit in ["1", "0", "0"] { keyboard.keys[digit].tap() }
        app.buttons["entryEditor.save"].tap()
        XCTAssertTrue(amount.waitForNonExistence(timeout: 5), app.debugDescription)

        let match = NSPredicate(format: "identifier BEGINSWITH %@ AND label CONTAINS %@ AND label CONTAINS %@",
                                "today.intake.", "Avena con yogur", "100 g")
        let logged = app.buttons.matching(match).firstMatch
        XCTAssertTrue(logged.waitForExistence(timeout: 5), app.debugDescription)
        // 55 g oats at 389 kcal and 160 g yogurt at 70 kcal yield 151.6 kcal per 100 g.
        XCTAssertTrue(logged.label.contains("151.6 kcal"), logged.label)
        XCTAssertEqual(logged.value as? String, "Pendiente de sincronizar")
        let entryID = logged.identifier
        app.terminate()

        let reopened = launch(demo: true, arguments: [fixture, offline])
        let pending = reopened.buttons[entryID]
        XCTAssertTrue(pending.waitForExistence(timeout: 5), reopened.debugDescription)
        XCTAssertEqual(pending.value as? String, "Pendiente de sincronizar")
        XCTAssertTrue(pending.label.contains("151.6 kcal"), pending.label)
        capture("Registro pendiente después de reabrir")
        reopened.terminate()

        let reconnected = launch(demo: true, arguments: [fixture])
        let synced = reconnected.buttons[entryID]
        XCTAssertTrue(synced.waitForExistence(timeout: 5), reconnected.debugDescription)
        let acknowledged = XCTNSPredicateExpectation(predicate: NSPredicate(format: "value != %@", "Pendiente de sincronizar"), object: synced)
        XCTAssertEqual(XCTWaiter.wait(for: [acknowledged], timeout: 10), .completed, reconnected.debugDescription)
        reconnected.buttons["Día anterior"].tap()
        XCTAssertTrue(synced.waitForNonExistence(timeout: 5), reconnected.debugDescription)
        reconnected.buttons["Día siguiente"].tap()
        XCTAssertTrue(synced.waitForExistence(timeout: 5), reconnected.debugDescription)
        XCTAssertEqual(reconnected.buttons.matching(match).count, 1, reconnected.debugDescription)
        XCTAssertTrue(synced.label.contains("151.6 kcal"), synced.label)
        capture("Registro único después de sincronizar")
    }

    @MainActor
    private func openJournalSearch(in app: XCUIApplication) -> XCUIElement {
        let add = app.buttons["today.add"]
        XCTAssertTrue(add.waitForExistence(timeout: 10))
        add.tap()
        let search = app.textFields["entryEditor.search"]
        XCTAssertTrue(search.waitForExistence(timeout: 5))
        search.tap()
        return search
    }

    @MainActor
    func testLocalDemoLiveDifferenceShowsPartialSodiumAsGramsChange() {
        let app = launch(demo: true)
        let add = app.buttons["today.add"]
        XCTAssertTrue(add.waitForExistence(timeout: 10))
        add.tap()
        let search = app.textFields["entryEditor.search"]
        XCTAssertTrue(search.waitForExistence(timeout: 5), app.debugDescription)
        search.tap()
        search.typeText("Avena integral")
        let choice = app.buttons["Avena integral"]
        XCTAssertTrue(choice.waitForExistence(timeout: 5), app.debugDescription)
        choice.tap()

        let amount = app.textFields["entryEditor.amount"]
        XCTAssertTrue(amount.waitForExistence(timeout: 5), app.debugDescription)
        amount.tap()
        let keyboard = app.keyboards.firstMatch
        XCTAssertTrue(keyboard.waitForExistence(timeout: 5), app.debugDescription)
        keyboard.keys["1"].tap()
        keyboard.keys["5"].tap()
        app.buttons["keyboard.done"].tap()
        let liveSummary = app.scrollViews.containing(.staticText, identifier: "HOY · DIFERENCIA EN VIVO").firstMatch
        // The day already has 85.9 mg observed. Avena integral adds 2 mg per 100 g.
        XCTAssertTrue(liveSummary.staticTexts["86 mg"].waitForExistence(timeout: 5), app.debugDescription)
        amount.tap()
        XCTAssertTrue(keyboard.waitForExistence(timeout: 5), app.debugDescription)
        keyboard.keys["0"].tap()
        app.buttons["keyboard.done"].tap()
        XCTAssertTrue(liveSummary.staticTexts["89 mg"].waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertTrue(liveSummary.staticTexts["Parcial"].exists, app.debugDescription)
        capture("Sodio parcial en la diferencia en vivo")
    }

    @MainActor
    private func assertEntryFooter(_ label: String, keyboard: XCUIElement, in app: XCUIApplication) {
        let save = app.buttons["entryEditor.save"]
        let done = app.buttons["keyboard.done"]
        XCTAssertTrue(save.isHittable, app.debugDescription)
        XCTAssertTrue(done.isHittable, app.debugDescription)
        XCTAssertEqual(save.label, label)
        XCTAssertGreaterThanOrEqual(save.frame.height, 44)
        XCTAssertFalse(save.frame.intersects(done.frame), app.debugDescription)
        XCTAssertEqual(save.frame.midY, done.frame.midY, accuracy: 1)
        XCTAssertLessThanOrEqual(save.frame.maxY, keyboard.frame.minY + 1, app.debugDescription)
    }

    @MainActor
    func testLocalDemoLargeTextKeepsDateSummaryAndActionsReachable() {
        let app = launch(demo: true, textSize: "UICTContentSizeCategoryAccessibilityXXXL")
        let journal = app.scrollViews.firstMatch
        let date = journal.buttons["today.date"]
        XCTAssertTrue(date.waitForExistence(timeout: 10), app.debugDescription)
        XCTAssertTrue(date.isHittable)
        XCTAssertTrue(app.buttons["today.add"].isHittable)
        let summary = journal.buttons["today.summary"]
        XCTAssertTrue(summary.isHittable)
        XCTAssertGreaterThan(summary.frame.height, 230, app.debugDescription)
        XCTAssertTrue(app.frame.contains(CGPoint(x: summary.frame.maxX, y: summary.frame.minY)))
        capture("Hoy con texto de accesibilidad")

        selectTab("foods", in: app)
        let search = app.textFields["foods.search"]
        let filters = app.buttons["foods.filters"]
        XCTAssertTrue(search.waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertTrue(search.isHittable)
        XCTAssertTrue(filters.isHittable)
        XCTAssertGreaterThanOrEqual(filters.frame.height, 44)
    }

    @MainActor
    func testLocalDemoCatalogFiltersCanBeCombinedAndCleared() {
        let app = launch(demo: true)
        selectTab("foods", in: app)
        let filters = app.buttons["foods.filters"]
        XCTAssertTrue(filters.waitForExistence(timeout: 5), app.debugDescription)
        let oats = app.buttons["foods.card.00000000-0000-4000-8000-000000000011"]
        let yogurt = app.buttons["foods.card.00000000-0000-4000-8000-000000000012"]
        XCTAssertTrue(oats.waitForExistence(timeout: 5), app.debugDescription)
        filters.tap()
        app.buttons["Manual"].tap()
        XCTAssertFalse(oats.exists, app.debugDescription)
        XCTAssertTrue(yogurt.exists, app.debugDescription)
        filters.tap()
        app.buttons["Solo alimentos con avisos"].tap()
        XCTAssertFalse(yogurt.exists, app.debugDescription)
        XCTAssertEqual(filters.value as? String, "Filtros activos")
        filters.tap()
        app.buttons["Solo alimentos con avisos"].tap()
        XCTAssertTrue(yogurt.exists, app.debugDescription)
        XCTAssertFalse(oats.exists, app.debugDescription)
        filters.tap()
        app.buttons["Todos"].tap()
        XCTAssertTrue(oats.waitForExistence(timeout: 5), app.debugDescription)
    }

    @MainActor
    func testLocalDemoEntryCanCreateFoodAndReturnToJournal() {
        let app = launch(demo: true)
        app.buttons["today.add"].tap()
        let search = app.textFields["entryEditor.search"]
        XCTAssertTrue(search.waitForExistence(timeout: 5), app.debugDescription)
        search.tap()
        search.typeText("Yogur")
        app.buttons["entryEditor.newFood"].tap()
        let name = app.textFields["Nombre"]
        XCTAssertTrue(name.waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertEqual(name.value as? String, "Yogur")
        XCTAssertTrue(dock(in: app).buttons["module.foods"].isSelected, app.debugDescription)

        let ai = app.textViews["catalog.ai.text"]
        catalogReveal(ai, in: app)
        ai.tap()
        ai.typeText("Yogur")
        app.buttons["catalog.ai.submit"].tap()
        let saveAndLog = app.buttons["Guardar y registrar"]
        catalogReveal(saveAndLog, in: app)
        XCTAssertTrue(saveAndLog.isEnabled, app.debugDescription)
        saveAndLog.tap()
        XCTAssertTrue(app.textFields["entryEditor.amount"].waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertFalse(app.buttons["entryEditor.save"].isEnabled)
        XCTAssertEqual(app.textFields["entryEditor.search"].value as? String, "Yogur griego natural")
    }

    @MainActor
    func testLocalDemoCalendarsShowWholeWeek() {
        let app = launch(demo: true)
        let date = app.buttons["today.date"]
        XCTAssertTrue(date.waitForExistence(timeout: 5))
        date.tap()
        let todayCalendar = wholeCalendar(in: app)
        selectDay(inNextMonthOf: todayCalendar)
        XCTAssertTrue(todayCalendar.waitForNonExistence(timeout: 5))
        XCTAssertNotEqual(date.value as? String, "Hoy")

        openProgress("Medidas", in: app)
        let weight = app.textFields["body.metric.peso_kg"]
        XCTAssertTrue(weight.waitForExistence(timeout: 5))
        XCTAssertEqual(weight.value as? String, "72")
        let bodyDate = app.buttons["Elegir fecha"]
        bodyDate.tap()
        let bodyCalendar = wholeCalendar(in: app)
        capture("Calendario de Medidas")
        let aboveCalendar = bodyCalendar.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0))
            .withOffset(CGVector(dx: 0, dy: -16))
        let bottom = app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.9))
        aboveCalendar.press(forDuration: 0.05, thenDragTo: bottom)
        XCTAssertTrue(bodyCalendar.waitForNonExistence(timeout: 5))
        XCTAssertEqual(weight.value as? String, "72")

        bodyDate.tap()
        _ = wholeCalendar(in: app)
        selectDay(inNextMonthOf: bodyCalendar)
        XCTAssertTrue(bodyCalendar.waitForNonExistence(timeout: 5))
        let changedDay = NSPredicate(format: "value != %@", "72")
        XCTAssertEqual(XCTWaiter.wait(for: [XCTNSPredicateExpectation(predicate: changedDay, object: weight)], timeout: 5), .completed)

        app.buttons["account.menu"].tap()
        app.buttons["account.profile"].tap()
        let birthDate = app.textFields.matching(NSPredicate(format: "placeholderValue == %@", "AAAA-MM-DD")).firstMatch
        XCTAssertTrue(birthDate.waitForExistence(timeout: 5))
        let originalBirthDate = birthDate.value as? String
        app.buttons["Elegir fecha"].tap()
        let profileCalendar = wholeCalendar(in: app)
        selectDay(inNextMonthOf: profileCalendar)
        XCTAssertTrue(profileCalendar.waitForNonExistence(timeout: 5))
        XCTAssertNotEqual(birthDate.value as? String, originalBirthDate)
    }

    @MainActor
    func testClearingDayPreservesWaterAfterReload() {
        let (app, intake) = launchDemoWithBreakfastIntake()
        let water = app.buttons["today.waterTotal"]
        let initialWater = water.value as? String
        XCTAssertTrue(initialWater?.contains("350") == true)
        app.buttons["module.more"].tap()
        app.buttons["Borrar día"].tap()
        let warning = app.staticTexts.matching(NSPredicate(format: "label CONTAINS %@", "2 registros de alimentos")).firstMatch
        XCTAssertTrue(warning.waitForExistence(timeout: 5))
        app.buttons["Borrar día"].tap()
        XCTAssertTrue(intake.waitForNonExistence(timeout: 5))
        app.buttons["Día anterior"].tap()
        XCTAssertTrue(app.buttons["today.intake.00000000-0000-4000-8000-000000000103"].waitForExistence(timeout: 5))
        app.buttons["Día siguiente"].tap()
        XCTAssertTrue(app.buttons["today.intake.00000000-0000-4000-8000-000000000103"].waitForNonExistence(timeout: 5))
        XCTAssertTrue(app.buttons["Contraer Desayuno"].waitForExistence(timeout: 5))
        XCTAssertFalse(intake.exists)
        XCTAssertEqual(water.value as? String, initialWater)
    }

    @MainActor
    func testWaterRemovesChronologicalLastTakeAfterReload() {
        let app = launch(demo: true)
        openWater(in: app)
        let amount = app.textFields["today.waterAmount"]
        let add = app.buttons["today.waterAddAmount"]
        let remove = app.buttons["today.waterRemoveLast"]
        func assertVolume(_ expected: String) {
            let label = NSPredicate(format: "identifier == %@ AND label BEGINSWITH %@", "today.waterTotal", expected + " ml")
            let water = app.descendants(matching: .any).matching(label).firstMatch
            XCTAssertTrue(water.waitForExistence(timeout: 5), app.debugDescription)
        }
        assertVolume("350")
        for (value, total) in [("250", "600"), ("175", "775")] {
            reveal(amount, in: app)
            amount.tap()
            amount.typeText(value)
            app.buttons["keyboard.done"].tap()
            reveal(add, in: app)
            add.tap()
            assertVolume(total)
        }
        app.buttons["sheet.close"].tap()
        app.buttons["Día anterior"].tap()
        app.buttons["Día siguiente"].tap()
        openWater(in: app)
        assertVolume("775")
        reveal(remove, in: app)
        remove.tap()
        assertVolume("600")
    }

    @MainActor
    func testLocalDemoCopiesFoodWithoutCopyingWater() {
        let app = launch(demo: true)
        let more = app.buttons["module.more"]
        XCTAssertTrue(more.waitForExistence(timeout: 10))
        more.tap()
        app.buttons["Copiar"].tap()
        XCTAssertTrue(app.staticTexts["Día copiado."].waitForExistence(timeout: 5))

        app.buttons["Día siguiente"].tap()
        XCTAssertNotEqual(app.buttons["today.date"].value as? String, "Hoy")
        more.tap()
        let paste = app.buttons.matching(NSPredicate(format: "label BEGINSWITH %@", "Pegar ")).firstMatch
        XCTAssertTrue(paste.waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertFalse(app.buttons["Ayer"].exists)
        paste.tap()
        XCTAssertTrue(app.staticTexts["2 registros copiados."].waitForExistence(timeout: 5), app.debugDescription)

        let breakfast = app.buttons.matching(NSPredicate(
            format: "identifier BEGINSWITH %@ AND label CONTAINS %@", "today.intake.", "Avena con yogur"
        )).firstMatch
        reveal(breakfast, in: app)
        let water = app.buttons["today.waterTotal"]
        let journal = app.scrollViews.firstMatch
        for _ in 0..<3 where !water.isHittable { journal.swipeDown() }
        XCTAssertTrue(water.isHittable, app.debugDescription)
        XCTAssertTrue((water.value as? String)?.hasPrefix("0 ml") == true, water.debugDescription)
        XCTAssertFalse(app.buttons["Quitar último registro de agua"].exists)
    }

    @MainActor
    func testLocalDemoAccountRegionUpdatesJournalAndDismissesOutside() {
        let app = launch(demo: true)
        let account = app.buttons["account.menu"]
        XCTAssertTrue(account.waitForExistence(timeout: 10))
        account.tap()
        let region = app.buttons["account.region"]
        XCTAssertTrue(region.waitForExistence(timeout: 5))
        region.tap()
        let imperial = app.buttons["Imperial · oz · fl oz"]
        XCTAssertTrue(imperial.waitForExistence(timeout: 5))
        imperial.tap()
        XCTAssertTrue(imperial.isSelected, app.debugDescription)
        let english = app.buttons["region.language.en"]
        XCTAssertTrue(english.exists, app.debugDescription)
        english.tap()
        XCTAssertTrue(app.staticTexts["Language and units"].waitForExistence(timeout: 5), app.debugDescription)
        app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.17)).tap()
        XCTAssertTrue(app.buttons["sheet.close"].waitForNonExistence(timeout: 5), app.debugDescription)
        XCTAssertEqual(dock(in: app).buttons["module.today"].label, "Today")
        openWater(in: app)
        let customWater = app.textFields["Amount (fl oz)"]
        XCTAssertTrue(customWater.waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertTrue(customWater.isHittable, app.debugDescription)
    }

    @MainActor
    func testFoodCSVImportsOnlyValidRowsAndSupportsSwipeUndo() {
        let app = launch(demo: true)
        selectTab("foods", in: app)
        let search = app.textFields["foods.search"]
        XCTAssertTrue(search.waitForExistence(timeout: 10))
        app.buttons["foods.filters"].tap()
        app.buttons["Importar"].tap()
        let editor = app.textViews["catalog.csv.text"].firstMatch
        let commit = app.buttons["catalog.csv.commit"]
        XCTAssertTrue(editor.waitForExistence(timeout: 5))
        XCTAssertFalse(commit.isEnabled)
        editor.tap()
        editor.typeText("name,kcal,protein_g,carbs_g,fat_g\nMuestra CSV,100,5,20,0\nMuestra invalida,100,,20,0")
        XCTAssertEqual(commit.label, "Importar 1", app.debugDescription)
        XCTAssertTrue(commit.isHittable, app.debugDescription)
        commit.tap()

        XCTAssertTrue(commit.waitForNonExistence(timeout: 5))
        let card = app.buttons.matching(NSPredicate(format: "label BEGINSWITH %@", "Muestra CSV")).firstMatch
        XCTAssertTrue(card.waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertFalse(app.staticTexts["Muestra invalida"].exists)
        catalogReveal(card, in: app)
        card.swipeLeft()
        let undo = app.buttons["Deshacer"]
        XCTAssertTrue(undo.waitForExistence(timeout: 3), app.debugDescription)
        XCTAssertFalse(card.exists)
        undo.tap()
        XCTAssertTrue(card.waitForExistence(timeout: 5), app.debugDescription)
    }

    @MainActor
    func testFoodDataCardValidatesEANAndPrefillsDemoNutrition() {
        let app = launch(demo: true)
        selectTab("foods", in: app)
        let create = dock(in: app).buttons["context.add"]
        XCTAssertEqual(create.label, "Nuevo alimento")
        XCTAssertTrue(create.waitForExistence(timeout: 10))
        create.tap()
        let ai = app.textViews["catalog.ai.text"]
        let submit = app.buttons["catalog.ai.submit"]
        XCTAssertTrue(ai.waitForExistence(timeout: 5))
        XCTAssertFalse(submit.isEnabled)
        ai.tap()
        ai.typeText("12345678")
        submit.tap()
        XCTAssertTrue(app.staticTexts["Código de barras inválido: dígito verificador no coincide, revísalo"].waitForExistence(timeout: 5))
        ai.tap()
        ai.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: 8) + "Yogur")
        submit.tap()
        let name = app.textFields["Nombre"]
        catalogReveal(name, in: app)
        XCTAssertEqual(name.value as? String, "Yogur griego natural")
    }

    @MainActor
    func testRecipeCatalogSearchPasteSaveAndReopen() throws {
        let app = launch(demo: true, locale: "es_ES")
        selectTab("recipes", in: app)
        let create = app.buttons["Nueva receta"]
        XCTAssertTrue(create.waitForExistence(timeout: 10))
        create.tap()
        let name = app.textFields["Nombre"]
        catalogReveal(name, in: app)
        name.tap()
        name.typeText("Receta de prueba")

        let search = app.textFields["recipes.ingredient.search"]
        catalogReveal(search, in: app, aboveKeyboard: true)
        let keyboard = app.keyboards.firstMatch
        print("Ingredient search before tap: field=\(search.frame), keyboard=\(keyboard.exists ? keyboard.frame : .zero)")
        capture("Recetas · buscador visible con Nombre editado")
        search.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5)).tap()
        search.typeText("Avena\n")
        XCTAssertEqual(search.value as? String, "Avena", app.debugDescription)
        let oatID = "00000000-0000-4000-8000-000000000011"
        let yogurtID = "00000000-0000-4000-8000-000000000012"
        let oat = app.buttons["recipes.ingredient.hit." + oatID]
        XCTAssertTrue(oat.waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertEqual(oat.label, "Avena integral")
        catalogReveal(oat, in: app)
        oat.tap()
        let amount = app.textFields["recipes.ingredient.amount." + oatID]
        catalogReveal(amount, in: app)
        amount.tap()
        let separator = keyboard.keys.matching(NSPredicate(format: "label IN %@", [".", ","])).firstMatch
        XCTAssertTrue(separator.waitForExistence(timeout: 5), app.debugDescription)
        let keyboardSeparator = separator.label
        keyboard.keys["1"].tap()
        keyboard.keys["2"].tap()
        separator.tap()
        keyboard.keys["5"].tap()
        XCTAssertEqual((amount.value as? String)?.replacingOccurrences(of: ",", with: "."), "12.5")
        let done = app.buttons["keyboard.done"]
        XCTAssertTrue(done.waitForExistence(timeout: 5))
        done.tap()
        XCTAssertTrue(keyboard.waitForNonExistence(timeout: 5))

        let paste = app.buttons["Pegar lista de ingredientes"]
        catalogReveal(paste, in: app)
        paste.tap()
        let editor = app.textViews["recipes.ingredient.paste"].firstMatch
        catalogReveal(editor, in: app)
        editor.tap()
        let unmatched = "3 g X"
        editor.typeText("12,64 g Yogur natural\n" + unmatched)
        let add = app.buttons["Añadir del texto"]
        catalogReveal(add, in: app)
        add.tap()
        XCTAssertTrue(app.staticTexts["1 añadidos"].waitForExistence(timeout: 5))
        XCTAssertEqual(editor.value as? String, unmatched)
        XCTAssertTrue(app.staticTexts["Revisa el nombre y la cantidad de esta línea."].exists)

        let save = app.buttons["Guardar"]
        catalogReveal(save, in: app)
        save.tap()
        XCTAssertTrue(app.staticTexts["Resuelve o retira las líneas pendientes del texto pegado antes de guardar."].waitForExistence(timeout: 5))
        // The offscreen TextEditor can report a zero frame while it has keyboard focus.
        catalogReveal(paste, in: app, aboveKeyboard: true)
        catalogReveal(editor, in: app)
        editor.coordinate(withNormalizedOffset: CGVector(dx: 0.9, dy: 0.18)).tap()
        editor.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: unmatched.count))
        XCTAssertFalse(add.isEnabled)

        let preview = app.staticTexts["Preview por 100 g"]
        catalogReveal(preview, in: app)
        XCTAssertTrue(preview.isHittable)
        let kcal = app.staticTexts.matching(NSPredicate(format: "label IN %@", ["228,6", "228.6"])).firstMatch
        XCTAssertTrue(kcal.exists, app.debugDescription)
        catalogReveal(save, in: app)
        save.tap()
        let card = app.buttons.matching(NSPredicate(format: "label BEGINSWITH %@", "Receta de prueba")).firstMatch
        XCTAssertTrue(card.waitForExistence(timeout: 10), app.debugDescription)
        catalogReveal(card, in: app)
        card.tap()
        XCTAssertTrue(app.staticTexts["Editar receta"].waitForExistence(timeout: 5))
        XCTAssertEqual(app.textFields["Nombre"].value as? String, "Receta de prueba")
        XCTAssertEqual(amount.value as? String, "12.5")
        let yogurt = app.textFields["recipes.ingredient.amount." + yogurtID]
        XCTAssertEqual(yogurt.value as? String, "12.64")

        let back = app.buttons["Volver"]
        catalogReveal(back, in: app)
        back.tap()
        let account = app.buttons["account.menu"]
        account.tap()
        app.buttons["account.region"].tap()
        app.buttons["Imperial · oz · fl oz"].tap()
        app.buttons["sheet.close"].tap()
        catalogReveal(card, in: app)
        card.tap()
        XCTAssertTrue(yogurt.waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertEqual(yogurt.value as? String, "0.45")
        catalogReveal(amount, in: app)
        amount.tap()
        XCTAssertTrue(separator.waitForExistence(timeout: 5), app.debugDescription)
        let original = try XCTUnwrap(amount.value as? String)
        amount.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: original.count))
        keyboard.keys["1"].tap()
        separator.tap()
        keyboard.keys["2"].tap()
        keyboard.keys["5"].tap()
        done.tap()
        XCTAssertTrue(keyboard.waitForNonExistence(timeout: 5))
        catalogReveal(save, in: app)
        save.tap()
        XCTAssertTrue(amount.waitForNonExistence(timeout: 5), app.debugDescription)
        XCTAssertTrue(card.waitForExistence(timeout: 5))

        account.tap()
        app.buttons["account.region"].tap()
        app.buttons.matching(NSPredicate(format: "label BEGINSWITH %@", "Métrico")).firstMatch.tap()
        app.buttons["sheet.close"].tap()
        catalogReveal(card, in: app)
        card.tap()
        XCTAssertTrue(yogurt.waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertEqual(try XCTUnwrap(Double(amount.value as? String ?? "")), 35.4, accuracy: 0.1)
        XCTAssertEqual(try XCTUnwrap(Double(yogurt.value as? String ?? "")), 12.64, accuracy: 0.1)
        print("R-03 | keyboard separator \(keyboardSeparator) | 12.5 g and pasted 12,64 g | 1.25 oz saved as 35.4 g, 12.64 g retained")
    }

    @MainActor
    func testBodyPhotoQueueRecoversAmbiguousWritesAfterRelaunch() throws {
        let fixture = "--ios-ui-body-photos=" + UUID().uuidString
        let fault = "--ios-ui-body-photo-lose-ack"
        func openPhotos(_ arguments: [String]) -> XCUIApplication {
            let app = launch(demo: true, arguments: [fixture] + arguments)
            openProgress("Medidas", in: app)
            catalogReveal(app.staticTexts["body.photos.fixture"], in: app)
            return app
        }
        func status(_ prefix: String, in app: XCUIApplication) throws -> String {
            let heading = app.staticTexts["body.photos.fixture"]
            let condition = NSPredicate(format: "value BEGINSWITH %@", prefix + " ")
            let observed = XCTNSPredicateExpectation(predicate: condition, object: heading)
            XCTAssertEqual(XCTWaiter.wait(for: [observed], timeout: 10), .completed, app.debugDescription)
            return String(try XCTUnwrap(heading.value as? String).dropFirst(prefix.count + 1))
        }
        func waitForPending(_ label: String, in app: XCUIApplication) {
            XCTAssertTrue(app.staticTexts[label].waitForExistence(timeout: 5), app.debugDescription)
            XCTAssertTrue(app.buttons["Reintentar"].firstMatch.waitForExistence(timeout: 5), app.debugDescription)
        }

        let initial = openPhotos([fault])
        let add = initial.buttons["Añadir fotos"]
        catalogReveal(add, in: initial)
        add.tap()
        let upload = "Subidas de fotos pendientes (1)"
        waitForPending(upload, in: initial)
        let identity = try status("staged", in: initial)
        XCTAssertTrue(identity.contains("00000000-0000-4000-8000-000000000001/"))
        XCTAssertEqual(identity.split(separator: " ").last?.count, 64)
        XCTAssertFalse(initial.buttons["Abrir foto"].exists)
        initial.terminate()

        let recovered = openPhotos([])
        XCTAssertEqual(try status("linked", in: recovered), identity)
        XCTAssertTrue(recovered.staticTexts[upload].waitForNonExistence(timeout: 5))
        let photo = recovered.buttons["Abrir foto"]
        XCTAssertTrue(photo.waitForExistence(timeout: 5), recovered.debugDescription)
        XCTAssertEqual(recovered.buttons.matching(identifier: "Abrir foto").count, 1)
        catalogReveal(photo, in: recovered)
        photo.tap()
        XCTAssertTrue(recovered.images["Foto de progreso"].waitForExistence(timeout: 5), recovered.debugDescription)
        recovered.terminate()

        let deleting = openPhotos([fault])
        let remove = deleting.buttons["Eliminar foto"]
        XCTAssertTrue(remove.waitForExistence(timeout: 5), deleting.debugDescription)
        catalogReveal(remove, in: deleting)
        let thumbnail = deleting.buttons["Abrir foto"]
        let topOfDock = dock(in: deleting).frame.minY
        for _ in 0..<4 where thumbnail.frame.maxY > topOfDock - 8 {
            let start = deleting.coordinate(withNormalizedOffset: CGVector(dx: 0.94, dy: 0.78))
            let end = deleting.coordinate(withNormalizedOffset: CGVector(dx: 0.94, dy: 0.45))
            start.press(forDuration: 0.05, thenDragTo: end, withVelocity: .slow, thenHoldForDuration: 0.12)
        }
        XCTAssertLessThanOrEqual(thumbnail.frame.maxY, topOfDock - 8, deleting.debugDescription)
        let removeCenter = remove.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5))
        print("M06 | abrir \(thumbnail.frame) | eliminar \(remove.frame) | toque \(removeCenter.screenPoint) | dock \(topOfDock)")
        capture("M06 · Control de borrado por encima del dock")
        removeCenter.tap()
        let confirm = deleting.staticTexts["¿Eliminar la foto?"]
        XCTAssertTrue(confirm.waitForExistence(timeout: 5), deleting.debugDescription)
        capture("M06 · Confirmación al tocar Eliminar foto")
        let cancel = deleting.buttons["Cancelar"]
        XCTAssertTrue(cancel.waitForExistence(timeout: 3))
        cancel.tap()
        XCTAssertTrue(confirm.waitForNonExistence(timeout: 3))
        XCTAssertEqual(try status("linked", in: deleting), identity)
        removeCenter.tap()
        XCTAssertTrue(confirm.waitForExistence(timeout: 5), deleting.debugDescription)
        let confirmButton = try XCTUnwrap(deleting.buttons.matching(identifier: "Eliminar foto").allElementsBoundByIndex.last)
        confirmButton.tap()
        let removal = "Borrados de fotos pendientes (1)"
        waitForPending(removal, in: deleting)
        XCTAssertEqual(try status("removing", in: deleting), identity)
        deleting.terminate()

        let cleared = openPhotos([])
        XCTAssertEqual(try status("deleted", in: cleared), identity)
        XCTAssertTrue(cleared.staticTexts[removal].waitForNonExistence(timeout: 5))
        XCTAssertFalse(cleared.buttons["Abrir foto"].exists)
        print("M-06 | same synthetic Storage path and SHA-256 through upload and delete recovery | \(identity)")
        cleared.terminate()
    }

    @MainActor
    func testUncachedMeasurementsCanBeCapturedOffline() {
        let fixture = ["--ios-ui-catalog", "--ios-ui-catalog-order=\(UUID().uuidString)"]
        let offline = "--ios-ui-catalog-offline"
        let waistID = "body.metric.cintura_cm"
        let errorTitle = "Error de Nutri"

        func openWaist(in app: XCUIApplication, verifyPriorWeight: Bool = false) -> XCUIElement {
            openProgress("Medidas", in: app)
            // Check the first lazy grid before scrolling it out of the accessibility tree.
            if verifyPriorWeight {
                let priorWeight = NSPredicate(format: "value == %@", "72")
                let weight = app.textFields["body.metric.peso_kg"]
                XCTAssertEqual(XCTWaiter.wait(for: [XCTNSPredicateExpectation(predicate: priorWeight, object: weight)], timeout: 15), .completed, app.debugDescription)
            }
            let waist = app.textFields[waistID]
            if !waist.exists {
                let more = app.buttons["Más medidas ▾"]
                reveal(more, in: app)
                more.tap()
            }
            reveal(waist, in: app)
            return waist
        }

        let first = launch(demo: true, arguments: fixture + ["--ios-ui-catalog-reset", offline])
        let waist = openWaist(in: first)
        XCTAssertTrue(waist.waitForExistence(timeout: 10), first.debugDescription)
        let enabled = NSPredicate(format: "enabled == true")
        XCTAssertEqual(XCTWaiter.wait(for: [XCTNSPredicateExpectation(predicate: enabled, object: waist)], timeout: 10), .completed)
        XCTAssertFalse(first.alerts[errorTitle].exists, first.debugDescription)
        waist.tap()
        waist.typeText("81")
        first.buttons["keyboard.done"].tap()
        XCTAssertFalse(first.alerts[errorTitle].exists, first.debugDescription)
        first.terminate()

        let captured = NSPredicate(format: "value == %@", "81")
        let reopened = launch(demo: true, arguments: fixture + [offline])
        let reopenedWaist = openWaist(in: reopened)
        XCTAssertEqual(XCTWaiter.wait(for: [XCTNSPredicateExpectation(predicate: captured, object: reopenedWaist)], timeout: 10), .completed)
        XCTAssertFalse(reopened.alerts[errorTitle].exists, reopened.debugDescription)
        reopened.terminate()

        let connected = launch(demo: true, arguments: fixture)
        let connectedWaist = openWaist(in: connected, verifyPriorWeight: true)
        XCTAssertEqual(XCTWaiter.wait(for: [XCTNSPredicateExpectation(predicate: captured, object: connectedWaist)], timeout: 10), .completed)
        let sync = connected.buttons.matching(NSPredicate(format: "label CONTAINS %@", "pendientes")).firstMatch
        XCTAssertTrue(sync.waitForNonExistence(timeout: 15), connected.debugDescription)
        XCTAssertFalse(connected.alerts[errorTitle].exists, connected.debugDescription)
        connected.terminate()

        let readback = launch(demo: true, arguments: fixture + ["--ios-ui-catalog-order-readback"])
        let syncedWaist = openWaist(in: readback, verifyPriorWeight: true)
        XCTAssertEqual(XCTWaiter.wait(for: [XCTNSPredicateExpectation(predicate: captured, object: syncedWaist)], timeout: 10), .completed)
    }

    @MainActor
    func testBodyDraftSurvivesTerminationDuringSave() {
        let fixture = "--body-draft-qa=" + UUID().uuidString
        let first = launch(demo: true, arguments: [fixture, "--body-draft-hold"])
        openProgress("Medidas", in: first)
        let weight = first.textFields["body.metric.peso_kg"]
        XCTAssertTrue(weight.waitForExistence(timeout: 10))
        XCTAssertEqual(weight.value as? String, "72")
        weight.tap()
        weight.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: 2) + "73")
        XCTAssertEqual(weight.value as? String, "73")
        first.buttons["Día anterior"].tap()
        XCTAssertTrue(first.staticTexts["body.draft.fixture.inFlight"].waitForExistence(timeout: 5))
        first.terminate()

        let restored = launch(demo: true, arguments: [fixture])
        openProgress("Medidas", in: restored)
        let recovered = restored.textFields["body.metric.peso_kg"]
        let saved = NSPredicate(format: "value == %@", "73")
        XCTAssertEqual(XCTWaiter.wait(for: [XCTNSPredicateExpectation(predicate: saved, object: recovered)], timeout: 5), .completed)
        restored.buttons["Día anterior"].tap()
        let previous = NSPredicate(format: "value != %@", "73")
        XCTAssertEqual(XCTWaiter.wait(for: [XCTNSPredicateExpectation(predicate: previous, object: recovered)], timeout: 5), .completed)
        restored.buttons["Día siguiente"].tap()
        XCTAssertEqual(XCTWaiter.wait(for: [XCTNSPredicateExpectation(predicate: saved, object: recovered)], timeout: 5), .completed)
    }

    @MainActor
    func testBodyAutosavesWhenChangingDateAndPromotesFavorite() {
        let app = launch(demo: true)
        openProgress("Medidas", in: app)
        let weight = app.textFields["body.metric.peso_kg"]
        XCTAssertTrue(weight.waitForExistence(timeout: 10))
        XCTAssertEqual(weight.value as? String, "72")
        weight.tap()
        weight.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: 2) + "73")
        app.buttons["Día anterior"].tap()
        let noWeight = NSPredicate(format: "value != %@", "73")
        XCTAssertEqual(XCTWaiter.wait(for: [XCTNSPredicateExpectation(predicate: noWeight, object: weight)], timeout: 5), .completed)
        app.buttons["Día siguiente"].tap()
        let savedWeight = NSPredicate(format: "value == %@", "73")
        XCTAssertEqual(XCTWaiter.wait(for: [XCTNSPredicateExpectation(predicate: savedWeight, object: weight)], timeout: 5), .completed)

        let more = app.buttons["Más medidas ▾"]
        catalogReveal(more, in: app)
        more.tap()
        let favorite = app.buttons["body.favorite.grasa_pct"]
        catalogReveal(favorite, in: app)
        XCTAssertFalse(favorite.isSelected)
        favorite.tap()
        let promoted = NSPredicate(format: "selected == true")
        XCTAssertEqual(XCTWaiter.wait(for: [XCTNSPredicateExpectation(predicate: promoted, object: favorite)], timeout: 5), .completed)
        // Switch sections to reopen Medidas with its extra measurements collapsed.
        app.segmentedControls.buttons["Dashboard"].tap()
        app.segmentedControls.buttons["Medidas"].tap()
        let fat = app.textFields["body.metric.grasa_pct"]
        XCTAssertTrue(fat.waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertEqual(fat.value as? String, "20.5")
        XCTAssertTrue(app.buttons["Más medidas ▾"].exists)
        XCTAssertTrue(favorite.isSelected)
    }

    @MainActor
    func testBodyCSVComplementThenReplaceExistingDay() {
        let app = launch(demo: true)
        openProgress("Medidas", in: app)
        let weight = app.textFields["body.metric.peso_kg"]
        XCTAssertTrue(weight.waitForExistence(timeout: 10))
        let today = DateFormatter()
        today.locale = Locale(identifier: "en_US_POSIX")
        today.dateFormat = "yyyy-MM-dd"
        let key = today.string(from: Date())
        let commit = app.buttons["catalog.csv.commit"]
        let journalTitle = app.staticTexts["Medidas del día"]
        for (value, replace) in [("74", false), ("75", true)] {
            let more = app.buttons["module.more"]
            XCTAssertTrue(more.waitForExistence(timeout: 5))
            more.tap()
            app.buttons["Importar"].tap()
            let editor = app.textViews["catalog.csv.text"].firstMatch
            XCTAssertTrue(editor.waitForExistence(timeout: 5))
            editor.tap()
            editor.typeText("day,peso_kg\n" + key + "," + value)
            let collision = app.staticTexts["1 días del CSV ya tienen medidas registradas."]
            XCTAssertTrue(collision.waitForExistence(timeout: 5), app.debugDescription)
            let option = app.buttons[replace ? "Reemplazar" : "Complementar"]
            let scroll = app.scrollViews.containing(.textView, identifier: "catalog.csv.text").firstMatch
            catalogReveal(option, in: app, scroll: scroll)
            if replace { option.tap() }
            XCTAssertTrue(option.isSelected)
            XCTAssertTrue(commit.isHittable)
            commit.tap()
            XCTAssertTrue(commit.waitForNonExistence(timeout: 5))
            XCTAssertTrue(journalTitle.waitForExistence(timeout: 5))
            XCTAssertEqual(weight.value as? String, value)
            let note = app.descendants(matching: .any)["body.note"].firstMatch
            if replace {
                XCTAssertNotEqual(note.value as? String, "Registro de demostración")
            } else {
                XCTAssertEqual(note.value as? String, "Registro de demostración")
            }
        }
    }

    @MainActor
    private func catalogReveal(_ element: XCUIElement, in app: XCUIApplication, scroll region: XCUIElement? = nil,
                               aboveKeyboard: Bool = false, maximumDrags: Int = 10) {
        let keyboard = app.keyboards.firstMatch
        func reachable() -> Bool {
            guard element.isHittable else { return false }
            return !aboveKeyboard || !keyboard.exists || element.frame.maxY <= keyboard.frame.minY - 4
        }
        guard !reachable() else { return }
        let scroll: XCUIElement
        if let region {
            scroll = region
        } else if element.exists {
            let matching = app.scrollViews.containing(element.elementType,
                                                     identifier: element.identifier.isEmpty ? element.label : element.identifier)
            scroll = matching.firstMatch.exists ? matching.firstMatch : app.scrollViews.firstMatch
        } else {
            scroll = app.scrollViews.firstMatch
        }

        for _ in 0..<maximumDrags where !reachable() {
            let frame = scroll.frame.intersection(app.frame)
            let tabs = dock(in: app)
            let keyboardTop = keyboard.exists ? keyboard.frame.minY - 50 : frame.maxY
            let tabTop = tabs.exists ? tabs.buttons.firstMatch.frame.minY - 12 : app.frame.maxY - 40
            let bottom = min(frame.maxY - 12, keyboardTop, tabTop)
            let top = frame.minY + 24
            guard bottom - top >= 44 else { break }
            let above = element.exists && element.frame.midY < top
            let x = frame.minX + frame.width * 0.92 - app.frame.minX
            let delta = min(235, (bottom - top) * 0.7)
            let startY = (above ? top : bottom) - app.frame.minY
            let endY = startY + (above ? delta : -delta)
            let origin = app.coordinate(withNormalizedOffset: .zero)
            let start = origin.withOffset(CGVector(dx: x, dy: startY))
            let end = origin.withOffset(CGVector(dx: x, dy: endY))
            start.press(forDuration: 0.05, thenDragTo: end, withVelocity: .slow, thenHoldForDuration: 0.15)
        }
        XCTAssertTrue(reachable(), app.debugDescription)
    }

    @MainActor
    func testEnglishProfileDatePlaceholder() {
        let app = launch(demo: true)
        let menu = app.buttons["account.menu"]
        XCTAssertTrue(menu.waitForExistence(timeout: 10))
        menu.tap()
        app.buttons["account.region"].tap()
        let en = app.buttons["region.language.en"]
        XCTAssertTrue(en.waitForExistence(timeout: 5))
        en.tap()
        XCTAssertTrue(app.staticTexts["Language and units"].waitForExistence(timeout: 5))
        app.buttons["sheet.close"].tap()
        XCTAssertTrue(app.buttons["sheet.close"].waitForNonExistence(timeout: 5))
        menu.tap()
        app.buttons["account.profile"].tap()
        let date = app.textFields.matching(NSPredicate(format: "placeholderValue IN %@", ["AAAA-MM-DD", "YYYY-MM-DD"])).firstMatch
        XCTAssertTrue(date.waitForExistence(timeout: 5))
        print("QA-I16 | English profile placeholder \(date.placeholderValue ?? "")")
        XCTAssertEqual(date.placeholderValue, "YYYY-MM-DD")
    }

    @MainActor
    func testRecipePreviewMicrosAndCoverage() {
        let app = launch(demo: true)
        selectTab("recipes", in: app)
        let recipe = app.buttons.matching(NSPredicate(format: "label BEGINSWITH %@", "Avena con yogur")).firstMatch
        XCTAssertTrue(recipe.waitForExistence(timeout: 10))
        catalogReveal(recipe, in: app)
        recipe.tap()
        let preview = app.staticTexts["Preview por 100 g"]
        catalogReveal(preview, in: app)
        XCTAssertTrue(preview.isHittable)
        let micros = app.buttons["recipes.preview.micros"]
        catalogReveal(micros, in: app)
        XCTAssertTrue(micros.isHittable)
        micros.tap()
        let sodium = app.staticTexts["Sodio"].exists
        let potassium = app.staticTexts["Potasio"].exists
        print("QA-I18 | compact recipe preview hittable | sodium shown \(sodium) | partial potassium shown \(potassium)")
        capture("QA-I18 preview compacto de receta")
        XCTAssertTrue(sodium && potassium)
        XCTAssertTrue(app.staticTexts.matching(NSPredicate(format: "label CONTAINS[c] %@", "(parcial)")).firstMatch.exists)
        XCTAssertTrue(app.staticTexts.matching(identifier: "Sin dato").firstMatch.exists)
    }

    @MainActor
    func testWeekdayGroupAccessibleAfterChange() {
        let app = launch(demo: true)
        let menu = app.buttons["account.menu"]
        XCTAssertTrue(menu.waitForExistence(timeout: 10))
        menu.tap()
        app.buttons["account.wizard"].tap()
        let begin = app.buttons["Comenzar"]
        XCTAssertTrue(begin.waitForExistence(timeout: 5))
        begin.tap()
        app.buttons["Siguiente"].tap()
        let monday = app.buttons["LUN"]
        XCTAssertTrue(monday.waitForExistence(timeout: 5))
        let original = monday.value as? String ?? ""
        monday.tap()
        XCTAssertTrue(app.staticTexts["6 días"].waitForExistence(timeout: 5))
        XCTAssertTrue(app.staticTexts["1 día"].exists)
        let updated = monday.value as? String ?? ""
        print("QA-I15 | label \(monday.label) | group counters 6 and 1 | accessible before [\(original)] after [\(updated)]")
        capture("QA-I15 tipos de día")
        XCTAssertEqual(original, "Entreno")
        XCTAssertEqual(updated, "Entreno largo")
    }

    @MainActor
    func testTargetDraftConfirmOnBackdropAndCloseWhenRestored() {
        let app = launch(demo: true)
        selectTab("targets", in: app)
        app.buttons["+ Programar"].tap()
        let name = app.textFields["Nombre de fase"]
        XCTAssertTrue(name.waitForExistence(timeout: 5))
        name.tap()
        name.typeText("Fase\n")
        let backdrop = app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.12))
        backdrop.tap()
        let confirm = app.alerts["¿Descartar los cambios sin guardar?"]
        XCTAssertTrue(confirm.waitForExistence(timeout: 5), app.debugDescription)
        confirm.buttons["Cancelar"].tap()
        XCTAssertEqual(name.value as? String, "Fase")
        name.tap()
        name.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: 4) + "\n")
        backdrop.tap()
        XCTAssertTrue(name.waitForNonExistence(timeout: 5), app.debugDescription)
        XCTAssertFalse(confirm.exists)
    }

    @MainActor
    func testDemoScheduledPhaseSwipeRequiresConfirmation() {
        let app = launch(demo: true)
        selectTab("targets", in: app)
        app.buttons["+ Programar"].tap()
        let name = app.textFields["Nombre de fase"]
        XCTAssertTrue(name.waitForExistence(timeout: 5), app.debugDescription)
        name.tap()
        name.typeText("Fase de prueba")
        let copy = app.buttons["Copiar semana vigente"]
        reveal(copy, in: app)
        copy.tap()
        let save = app.buttons["Guardar"]
        reveal(save, in: app)
        save.tap()

        let phase = app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH %@", "targets.phase.")).firstMatch
        XCTAssertTrue(phase.waitForExistence(timeout: 5), app.debugDescription)
        reveal(phase, in: app)
        let center = phase.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5))
        center.press(forDuration: 0.06, thenDragTo: center.withOffset(CGVector(dx: -28, dy: 0)))
        XCTAssertFalse(app.buttons["Editar"].isHittable && app.staticTexts["FASE PROGRAMADA"].exists)
        XCTAssertFalse(app.buttons["Borrar fase"].exists)
        phase.tap()
        XCTAssertTrue(app.staticTexts["FASE PROGRAMADA"].waitForExistence(timeout: 5), app.debugDescription)
        app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.12)).tap()
        XCTAssertTrue(app.staticTexts["FASE PROGRAMADA"].waitForNonExistence(timeout: 5))

        phase.swipeLeft()
        let confirm = app.buttons["Borrar fase"]
        XCTAssertTrue(confirm.waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertFalse(app.buttons["Deshacer"].exists)
        app.buttons["Cancelar"].tap()
        XCTAssertTrue(phase.isHittable, app.debugDescription)
        phase.swipeLeft()
        XCTAssertTrue(confirm.waitForExistence(timeout: 5))
        confirm.tap()
        XCTAssertTrue(phase.waitForNonExistence(timeout: 5), app.debugDescription)
        XCTAssertTrue(app.staticTexts["Sin fases programadas"].exists)
    }

    @MainActor
    func testDemoSpecificTargetCanOpenEditSwipeAndUndo() {
        let app = launch(demo: true)
        selectTab("targets", in: app)
        let add = app.buttons["+ Añadir"]
        reveal(add, in: app)
        add.tap()
        let reason = app.textFields["Motivo"]
        XCTAssertTrue(reason.waitForExistence(timeout: 5), app.debugDescription)
        reason.tap()
        reason.typeText("Fecha de prueba")
        let save = app.buttons["Guardar"]
        reveal(save, in: app)
        save.tap()
        XCTAssertTrue(app.staticTexts["Añade un objetivo o límite para esta fecha."].waitForExistence(timeout: 5))
        let energy = app.textFields["Kcal"].firstMatch
        catalogReveal(energy, in: app, aboveKeyboard: true)
        energy.tap()
        energy.typeText("2100")
        app.buttons["keyboard.done"].tap()
        reveal(save, in: app)
        save.tap()

        let row = app.buttons.matching(NSPredicate(format: "identifier BEGINSWITH %@", "targets.override.")).firstMatch
        XCTAssertTrue(row.waitForExistence(timeout: 5), app.debugDescription)
        reveal(row, in: app)
        row.tap()
        XCTAssertTrue(app.staticTexts["Fecha de prueba"].waitForExistence(timeout: 5), app.debugDescription)
        app.buttons["Editar"].tap()
        XCTAssertTrue(reason.waitForExistence(timeout: 5), app.debugDescription)
        app.buttons["Cancelar"].tap()
        XCTAssertTrue(app.staticTexts["Fecha de prueba"].waitForExistence(timeout: 5), app.debugDescription)
        app.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.12)).tap()

        row.swipeLeft()
        let undo = app.buttons["Deshacer"]
        XCTAssertTrue(undo.waitForExistence(timeout: 3), app.debugDescription)
        XCTAssertFalse(row.exists)
        XCTAssertFalse(app.buttons["Borrar fase"].exists)
        undo.tap()
        XCTAssertTrue(row.waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertTrue(row.label.contains("Fecha de prueba"), row.label)
    }

    @MainActor
    func testDemoDashboardLongRangeLeavesPresetsAndUndoAccessible() {
        let app = launch(demo: true)
        openProgress("Dashboard", in: app)
        let custom = app.buttons["Custom"]
        XCTAssertTrue(custom.waitForExistence(timeout: 5), app.debugDescription)
        custom.tap()
        let manual = app.buttons.matching(NSPredicate(format: "label BEGINSWITH %@", "Personalizado…")).firstMatch
        XCTAssertTrue(manual.waitForExistence(timeout: 5), app.debugDescription)
        manual.tap()
        let name = "Rango personalizado de prueba " + String(UUID().uuidString.prefix(8))
        let field = app.textFields["Nombre (opcional)"]
        XCTAssertTrue(field.waitForExistence(timeout: 5), app.debugDescription)
        field.tap()
        field.typeText(name)
        app.buttons["Guardar rango"].tap()
        let saved = app.buttons[name]
        XCTAssertTrue(saved.waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertTrue(app.buttons["dashboard.preset.Hoy"].isHittable, app.debugDescription)
        XCTAssertLessThanOrEqual(saved.frame.width, 170, app.debugDescription)

        saved.tap()
        let delete = app.buttons["Eliminar rango"].firstMatch
        XCTAssertTrue(delete.waitForExistence(timeout: 5), app.debugDescription)
        delete.tap()
        let undo = app.buttons["Deshacer"]
        XCTAssertTrue(undo.waitForExistence(timeout: 3), app.debugDescription)
        undo.tap()
        XCTAssertTrue(saved.waitForExistence(timeout: 3), app.debugDescription)
        saved.tap()
        delete.tap()
        XCTAssertTrue(custom.waitForExistence(timeout: 3), app.debugDescription)
    }

    @MainActor
    func testDemoDashboardChartReopensWithItsSelectedVariable() {
        let app = launch(demo: true)
        openProgress("Dashboard", in: app)
        app.buttons["Mis gráficas"].tap()
        let newChart = dock(in: app).buttons["context.add"]
        XCTAssertTrue(newChart.waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertEqual(newChart.label, "Nueva gráfica")
        newChart.tap()
        let save = app.buttons["Guardar gráfica"]
        XCTAssertTrue(save.waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertFalse(save.isEnabled)
        let protein = app.buttons["dashboard.chart.variable.protein_g"]
        let chartForm = app.scrollViews.containing(.button, identifier: "dashboard.chart.variable.protein_g").firstMatch
        revealDashboardControl(protein, in: chartForm, app: app)
        protein.tap()
        XCTAssertTrue(save.isEnabled)
        save.tap()

        let options = app.buttons["Opciones de la gráfica"]
        XCTAssertTrue(options.waitForExistence(timeout: 5), app.debugDescription)
        reveal(options, in: app)
        options.tap()
        app.buttons["Editar"].tap()
        XCTAssertTrue(app.staticTexts["Editar gráfica"].waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertTrue(protein.isSelected, app.debugDescription)
    }

    @MainActor
    func testDemoDashboardRadarTapShowsNutrientPercentage() {
        let app = launch(demo: true)
        openProgress("Dashboard", in: app)
        app.buttons["Análisis estándar"].tap()
        let today = app.buttons["dashboard.preset.Hoy"]
        XCTAssertTrue(today.waitForExistence(timeout: 5), app.debugDescription)
        today.tap()
        let radar = app.descendants(matching: .any).matching(identifier: "dashboard.radar").firstMatch
        XCTAssertTrue(radar.waitForExistence(timeout: 5), app.debugDescription)
        let scroll = app.scrollViews.containing(.any, identifier: "dashboard.radar").firstMatch
        revealDashboardControl(radar, in: scroll, app: app)
        let point = radar.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.48))
        point.tap()
        let value = app.staticTexts["dashboard.radar.value"]
        XCTAssertTrue(value.waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertEqual(value.label, "Fibra · 50%")
        point.tap()
        XCTAssertTrue(value.waitForNonExistence(timeout: 3), app.debugDescription)
    }

    @MainActor
    private func revealDashboardControl(_ element: XCUIElement, in scroll: XCUIElement, app: XCUIApplication) {
        XCTAssertTrue(scroll.exists && element.exists, app.debugDescription)
        for _ in 0..<12 {
            let viewport = scroll.frame
            let target = CGPoint(x: element.frame.midX, y: element.frame.midY)
            if viewport.insetBy(dx: 0, dy: 24).contains(target) { break }
            let limit = viewport.height * 0.44
            let movement = min(limit, max(-limit, viewport.midY - target.y))
            let from = scroll.coordinate(withNormalizedOffset: CGVector(dx: 0.12, dy: 0.5))
            let to = from.withOffset(CGVector(dx: 0, dy: movement))
            from.press(forDuration: 0.05, thenDragTo: to, withVelocity: .slow, thenHoldForDuration: 0.3)
        }
        XCTAssertTrue(element.isHittable, app.debugDescription)
        XCTAssertTrue(scroll.frame.insetBy(dx: 0, dy: 24).contains(CGPoint(x: element.frame.midX, y: element.frame.midY)), app.debugDescription)
    }

    @MainActor
    func testDemoPhaseRulePauseDateCanBePickedAndCleared() {
        let app = launch(demo: true)
        selectTab("targets", in: app)
        let rules = app.buttons["Editar reglas"]
        XCTAssertTrue(rules.waitForExistence(timeout: 5), app.debugDescription)
        rules.tap()
        let pause = app.buttons["Pausar reglas hasta"]
        reveal(pause, in: app)
        XCTAssertEqual(pause.value as? String, "AAAA-MM-DD")
        pause.tap()
        let calendar = wholeCalendar(in: app)
        selectDay(inNextMonthOf: calendar)
        let done = app.buttons["Listo"]
        XCTAssertTrue(done.waitForExistence(timeout: 5), app.debugDescription)
        done.tap()

        let clearDate = app.buttons["Quitar"]
        XCTAssertTrue(clearDate.waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertFalse((pause.value as? String ?? "").isEmpty)
        XCTAssertNotEqual(pause.value as? String, "AAAA-MM-DD")
        clearDate.tap()
        XCTAssertTrue(clearDate.waitForNonExistence(timeout: 5), app.debugDescription)
        XCTAssertEqual(pause.value as? String, "AAAA-MM-DD")
    }

    @MainActor
    private func wholeCalendar(in app: XCUIApplication) -> XCUIElement {
        let calendar = app.datePickers.firstMatch
        XCTAssertTrue(calendar.waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertGreaterThanOrEqual(calendar.frame.width, 280)
        return calendar
    }

    @MainActor
    private func selectDay(inNextMonthOf calendar: XCUIElement) {
        let next = calendar.buttons["DatePicker.NextMonth"]
        let heading = calendar.buttons["DatePicker.Show"]
        XCTAssertTrue(next.isHittable, calendar.debugDescription)
        let previous = heading.value as? String ?? ""
        next.tap()
        let changed = NSPredicate(format: "value != %@ AND value != nil", previous)
        XCTAssertEqual(XCTWaiter.wait(for: [XCTNSPredicateExpectation(predicate: changed, object: heading)], timeout: 5),
                       .completed, calendar.debugDescription)
        let month = (heading.value as? String ?? "")
            .replacingOccurrences(of: #"\s+(?:de\s+)?\d{4}$"#, with: "", options: .regularExpression)
        XCTAssertFalse(month.isEmpty, calendar.debugDescription)
        // The month transition can expose days from both grids in the same snapshot.
        let dayLabel = #"(?i)^(Hoy, )?[^,]+, (8|9|1[0-4]) de "# + NSRegularExpression.escapedPattern(for: month) + "$"
        let days = calendar.buttons.matching(NSPredicate(format: "label MATCHES %@", dayLabel))
        let sevenDays = NSPredicate(format: "count == 7")
        XCTAssertEqual(XCTWaiter.wait(for: [XCTNSPredicateExpectation(predicate: sevenDays, object: days)], timeout: 5),
                       .completed, calendar.debugDescription)
        let week = days.allElementsBoundByAccessibilityElement.filter(\.isHittable)
        let columns = Set(week.map { Int($0.frame.midX.rounded()) })
        XCTAssertEqual(columns.count, 7, calendar.debugDescription)
        week.first?.tap()
    }

    @MainActor
    func testDemoExitHitArea() {
        for (theme, corner) in [("dark", CGFloat(0.05)), ("light", CGFloat(0.95))] {
            let app = launch(demo: true, theme: theme)
            let exit = app.buttons["Salir"]
            XCTAssertTrue(exit.waitForExistence(timeout: 10))
            XCTAssertGreaterThanOrEqual(exit.frame.width, 44)
            XCTAssertGreaterThanOrEqual(exit.frame.height, 44)
            exit.coordinate(withNormalizedOffset: CGVector(dx: corner, dy: corner)).tap()
            XCTAssertTrue(app.textFields["login.email"].waitForExistence(timeout: 5), theme)
        }
    }

    @MainActor
    func testPendingStateIsAccessibleOnTheIntakeButton() {
        let app = launch(demo: true, arguments: ["--ios-ui-pending-entry"])
        let pending = app.buttons["today.intake.00000000-0000-4000-8000-000000000100"]
        XCTAssertTrue(pending.waitForExistence(timeout: 10))
        XCTAssertEqual(pending.value as? String, "Pendiente de sincronizar")
        let synced = app.buttons["today.intake.00000000-0000-4000-8000-000000000101"]
        reveal(synced, in: app)
        XCTAssertNotEqual(synced.value as? String, "Pendiente de sincronizar")
    }

    @MainActor
    func testCancelledDragResetsUntaggedSection() {
        let (app, breakfast) = launchDemoWithBreakfastIntake()
        let untagged = app.buttons["Contraer Sin etiqueta"]
        let summary = app.buttons["today.summary"]
        XCTAssertFalse(untagged.exists)
        XCTAssertTrue(summary.isHittable)
        let from = breakfast.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5))
        let invalidTarget = summary.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5))
        from.press(forDuration: 1.0, thenDragTo: invalidTarget, withVelocity: .slow, thenHoldForDuration: 0.7)
        let showed = untagged.exists
        let vanished = untagged.waitForNonExistence(timeout: 2)
        print("QA-I11 | untargeted drag leaves section visible \(showed) | removed within 2 s \(vanished)")
        XCTAssertTrue(breakfast.exists)
        if !vanished {
            capture("QA-I11 después de soltar fuera")
        }
        XCTAssertTrue(vanished, app.debugDescription)
    }

    @MainActor
    func testUnchangedImperialWaterRoundTrip() {
        let app = launch(demo: true)
        openWater(in: app)
        let settings = app.buttons["today.waterSettings"]
        settings.tap()
        let amount = app.textFields["today.waterSize"]
        XCTAssertTrue(amount.waitForExistence(timeout: 5))
        let original = amount.value as? String ?? ""
        amount.tap()
        amount.typeText(String(repeating: XCUIKeyboardKey.delete.rawValue, count: original.count) + "250")
        app.buttons["keyboard.done"].tap()
        app.buttons["today.waterSave"].tap()
        XCTAssertTrue(amount.waitForNonExistence(timeout: 5))
        app.buttons["sheet.close"].tap()

        let account = app.buttons["account.menu"]
        account.tap()
        app.buttons["account.region"].tap()
        app.buttons["Imperial · oz · fl oz"].tap()
        app.buttons["sheet.close"].tap()
        openWater(in: app)
        settings.tap()
        XCTAssertTrue(amount.waitForExistence(timeout: 5))
        let displayed = amount.value as? String ?? ""
        XCTAssertEqual(displayed, "8.5")
        app.buttons["today.waterSave"].tap()
        XCTAssertTrue(amount.waitForNonExistence(timeout: 5))
        app.buttons["sheet.close"].tap()

        account.tap()
        app.buttons["account.region"].tap()
        let metric = app.buttons.matching(NSPredicate(format: "label BEGINSWITH %@", "Métrico")).firstMatch
        XCTAssertTrue(metric.waitForExistence(timeout: 5))
        metric.tap()
        app.buttons["sheet.close"].tap()
        openWater(in: app)
        settings.tap()
        XCTAssertTrue(amount.waitForExistence(timeout: 5))
        let observed = amount.value as? String ?? ""
        print("QA-I06 | started 250 ml | imperial \(displayed) fl oz | saved without modification and read \(observed) ml")
        capture("Tamaño de vaso después de guardar")
        XCTAssertEqual(observed, "250")
    }

    @MainActor
    func testLongPressMovesIntakeToAnotherMeal() {
        let (app, breakfast) = launchDemoWithBreakfastIntake()
        let dinner = app.buttons["Contraer Cena"]
        reveal(dinner, in: app)
        let scroll = app.scrollViews.firstMatch
        let tabs = dock(in: app)
        let clearance: CGFloat = 64
        // Keep the drop clear of the dock even when both controls are already hittable.
        if dinner.frame.maxY > tabs.frame.minY - clearance {
            let start = scroll.coordinate(withNormalizedOffset: CGVector(dx: 0.94, dy: 0.66))
            let end = scroll.coordinate(withNormalizedOffset: CGVector(dx: 0.94, dy: 0.43))
            start.press(forDuration: 0.05, thenDragTo: end, withVelocity: .slow, thenHoldForDuration: 0.15)
        }
        XCTAssertTrue(breakfast.isHittable && dinner.isHittable, app.debugDescription)
        XCTAssertGreaterThan(breakfast.frame.midY, scroll.frame.minY, app.debugDescription)
        XCTAssertLessThanOrEqual(dinner.frame.maxY, tabs.frame.minY - clearance, app.debugDescription)
        print("Meal drag before lift: entry=\(breakfast.frame), dinner=\(dinner.frame), dock=\(tabs.frame)")
        let dinnerBeforeMove = dinner.value as? String
        let from = breakfast.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5))
        let to = dinner.coordinate(withNormalizedOffset: CGVector(dx: 0.55, dy: 0.5))
        from.press(forDuration: 1.0, thenDragTo: to, withVelocity: .slow, thenHoldForDuration: 0.7)
        let updatedDinner = NSPredicate(format: "value != %@", dinnerBeforeMove ?? "")
        XCTAssertEqual(XCTWaiter.wait(for: [XCTNSPredicateExpectation(predicate: updatedDinner, object: dinner)], timeout: 5),
                       .completed, app.debugDescription)
        XCTAssertFalse(app.buttons["Guardar"].exists)
        XCTAssertFalse(app.buttons["Deshacer"].exists)
        dinner.tap()
        XCTAssertTrue(breakfast.waitForNonExistence(timeout: 5), app.debugDescription)
        app.buttons["Expandir Cena"].tap()
        XCTAssertTrue(breakfast.waitForExistence(timeout: 5), app.debugDescription)
    }

    @MainActor
    func testOfflineDragMovesPendingAndConfirmedIntakesAcrossMeals() {
        let fixture = ["--ios-ui-catalog", "--ios-ui-catalog-order=\(UUID().uuidString)"]
        let offline = "--ios-ui-catalog-offline"
        let confirmedID = "today.intake.00000000-0000-4000-8000-000000000100"
        let raspberriesID = "today.intake.00000000-0000-4000-8000-000000000101"
        let pendingState = "Pendiente de sincronizar"
        let warm = launch(demo: true, arguments: fixture + ["--ios-ui-catalog-reset"])
        let confirmed = warm.buttons[confirmedID]
        XCTAssertTrue(confirmed.waitForExistence(timeout: 10))
        XCTAssertNotEqual(confirmed.value as? String, pendingState)
        let confirmedNutrients = confirmed.label
        XCTAssertTrue(warm.buttons["Contraer Cena"].waitForExistence(timeout: 5))
        warm.terminate()

        let app = launch(demo: true, arguments: fixture + [offline])
        let add = app.buttons["Añadir a Desayuno"]
        XCTAssertTrue(add.waitForExistence(timeout: 5))
        reveal(add, in: app)
        add.tap()
        let search = app.textFields["entryEditor.search"]
        XCTAssertTrue(search.waitForExistence(timeout: 5))
        search.tap()
        search.typeText("Yogur natural")
        let choice = app.buttons["entryEditor.choice.f:00000000-0000-4000-8000-000000000012"]
        XCTAssertTrue(choice.waitForExistence(timeout: 5))
        catalogReveal(choice, in: app, aboveKeyboard: true)
        choice.tap()
        let amount = app.textFields["entryEditor.amount"]
        XCTAssertTrue(amount.waitForExistence(timeout: 5))
        amount.tap()
        let keyboard = app.keyboards.firstMatch
        XCTAssertTrue(keyboard.waitForExistence(timeout: 5))
        for digit in ["1", "0", "0"] { keyboard.keys[digit].tap() }
        app.buttons["entryEditor.save"].tap()
        XCTAssertTrue(amount.waitForNonExistence(timeout: 5))

        let yogurtMatch = NSPredicate(format: "identifier BEGINSWITH %@ AND label CONTAINS %@", "today.intake.", "Yogur natural")
        let added = app.buttons.matching(yogurtMatch).firstMatch
        XCTAssertTrue(added.waitForExistence(timeout: 5))
        XCTAssertEqual(added.value as? String, pendingState)
        let addedID = added.identifier
        let addedNutrients = added.label
        XCTAssertTrue(addedNutrients.contains("100 g"))
        XCTAssertTrue(addedNutrients.contains("70 kcal"))

        func drag(_ source: XCUIElement, onto destination: XCUIElement, in app: XCUIApplication) {
            reveal(source, in: app)
            reveal(destination, in: app)
            XCTAssertTrue(source.isHittable)
            let from = source.coordinate(withNormalizedOffset: CGVector(dx: 0.5, dy: 0.5))
            let to = destination.coordinate(withNormalizedOffset: CGVector(dx: 0.55, dy: 0.5))
            from.press(forDuration: 1, thenDragTo: to, withVelocity: .slow, thenHoldForDuration: 0.7)
        }
        func assertDinner(_ app: XCUIApplication, contains ids: [String]) {
            let dinner = app.buttons["Contraer Cena"]
            reveal(dinner, in: app)
            dinner.tap()
            for id in ids {
                XCTAssertTrue(app.buttons[id].waitForNonExistence(timeout: 5), "Cena debe contener \(id)")
            }
            app.buttons["Expandir Cena"].tap()
            for id in ids { XCTAssertTrue(app.buttons[id].waitForExistence(timeout: 5)) }
        }
        func assertRows(_ app: XCUIApplication, pending: Bool) {
            for (id, nutrients) in [(confirmedID, confirmedNutrients), (addedID, addedNutrients)] {
                let row = app.buttons[id]
                XCTAssertTrue(row.waitForExistence(timeout: 5))
                XCTAssertEqual(row.label, nutrients)
                XCTAssertEqual(row.value as? String == pendingState, pending)
            }
            XCTAssertEqual(app.buttons.matching(yogurtMatch).count, 1)
        }

        drag(app.buttons[addedID], onto: app.buttons["Contraer Cena"], in: app)
        assertDinner(app, contains: [addedID])
        drag(app.buttons[addedID], onto: app.buttons[raspberriesID], in: app)
        XCTAssertLessThan(app.buttons[addedID].frame.minY, app.buttons[raspberriesID].frame.minY)
        drag(app.buttons[confirmedID], onto: app.buttons["Contraer Cena"], in: app)
        assertDinner(app, contains: [addedID, confirmedID])
        drag(app.buttons[confirmedID], onto: app.buttons[raspberriesID], in: app)
        XCTAssertLessThan(app.buttons[confirmedID].frame.minY, app.buttons[raspberriesID].frame.minY)
        assertRows(app, pending: true)
        app.terminate()

        let reopened = launch(demo: true, arguments: fixture + [offline])
        assertRows(reopened, pending: true)
        assertDinner(reopened, contains: [addedID, confirmedID])
        XCTAssertLessThan(reopened.buttons[addedID].frame.minY, reopened.buttons[confirmedID].frame.minY)
        XCTAssertLessThan(reopened.buttons[confirmedID].frame.minY, reopened.buttons[raspberriesID].frame.minY)
        reopened.terminate()

        let reconnected = launch(demo: true, arguments: fixture)
        let sync = reconnected.buttons.matching(NSPredicate(format: "label BEGINSWITH %@", "Sincronizando")).firstMatch
        XCTAssertTrue(reconnected.buttons[addedID].waitForExistence(timeout: 10))
        let settled = NSPredicate(format: "value != %@", pendingState)
        XCTAssertEqual(XCTWaiter.wait(for: [XCTNSPredicateExpectation(predicate: settled, object: reconnected.buttons[addedID])],
                                       timeout: 10), .completed)
        XCTAssertFalse(sync.exists)
        assertRows(reconnected, pending: false)
        reconnected.terminate()

        // Read from the test server with an independent, empty client cache.
        let readback = launch(demo: true, arguments: fixture + ["--ios-ui-catalog-order-readback"])
        assertRows(readback, pending: false)
        assertDinner(readback, contains: [addedID, confirmedID])
        XCTAssertLessThan(readback.buttons[addedID].frame.minY, readback.buttons[confirmedID].frame.minY)
        XCTAssertLessThan(readback.buttons[confirmedID].frame.minY, readback.buttons[raspberriesID].frame.minY)
    }

    @MainActor
    func testSoftwareDecimalKeyboardDonePreservesWaterAmount() {
        let app = launch(demo: true)
        openWater(in: app)
        let settings = app.buttons["today.waterSettings"]
        settings.tap()

        let amount = app.textFields["today.waterSize"]
        XCTAssertTrue(amount.waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertEqual(amount.value as? String, "350")
        amount.tap()
        let keyboard = app.keyboards.firstMatch
        let decimal = keyboard.keys.matching(NSPredicate(format: "label IN %@", [".", ","])).firstMatch
        XCTAssertTrue(decimal.waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertFalse(keyboard.keys["q"].exists)
        decimal.tap()
        keyboard.keys["5"].tap()

        let done = app.buttons["keyboard.done"]
        XCTAssertTrue(done.waitForExistence(timeout: 5), app.debugDescription)
        done.tap()
        XCTAssertTrue(keyboard.waitForNonExistence(timeout: 5), app.debugDescription)
        app.buttons["today.waterSave"].tap()
        XCTAssertTrue(amount.waitForNonExistence(timeout: 5), app.debugDescription)

        reveal(settings, in: app)
        settings.tap()
        XCTAssertTrue(amount.waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertEqual((amount.value as? String)?.replacingOccurrences(of: ",", with: "."), "350.5")
    }

    @MainActor
    func testRuleCountAndCarbAdjustmentUseDifferentSoftwareKeyboards() {
        let app = launch(demo: true)
        selectTab("targets", in: app)
        let rules = app.buttons["Editar reglas"]
        XCTAssertTrue(rules.waitForExistence(timeout: 5), app.debugDescription)
        rules.tap()
        app.buttons["+ Estancamiento"].tap()

        let days = app.textFields["Días"]
        reveal(days, in: app)
        days.tap()
        let keyboard = app.keyboards.firstMatch
        XCTAssertTrue(keyboard.keys["1"].waitForExistence(timeout: 5), app.debugDescription)
        let decimal = keyboard.keys.matching(NSPredicate(format: "label IN %@", [".", ","])).firstMatch
        XCTAssertFalse(decimal.exists)
        XCTAssertFalse(keyboard.keys["q"].exists)
        app.buttons["keyboard.done"].tap()
        XCTAssertTrue(keyboard.waitForNonExistence(timeout: 5), app.debugDescription)

        let delta = app.textFields["Δ carbs (g)"]
        reveal(delta, in: app)
        delta.tap()
        let minus = keyboard.keys.matching(NSPredicate(format: "label IN %@", ["-", "−"])).firstMatch
        XCTAssertTrue(minus.waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertTrue(decimal.exists, app.debugDescription)
        app.buttons["keyboard.done"].tap()
        XCTAssertTrue(keyboard.waitForNonExistence(timeout: 5), app.debugDescription)
    }

    @MainActor
    private func launchDemoWithBreakfastIntake(longJournal: Bool = false) -> (XCUIApplication, XCUIElement) {
        let app = launch(demo: true, longJournal: longJournal)
        XCTAssertTrue(app.staticTexts["Demo con datos de ejemplo — los cambios se borran solos."].waitForExistence(timeout: 10))
        let intake = app.buttons["today.intake.00000000-0000-4000-8000-000000000100"]
        reveal(intake, in: app)
        return (app, intake)
    }

    @MainActor
    private func reveal(_ intake: XCUIElement, in app: XCUIApplication) {
        catalogReveal(intake, in: app)
    }

    @MainActor
    private func openWater(in app: XCUIApplication) {
        let water = app.buttons["today.waterTotal"]
        XCTAssertTrue(water.waitForExistence(timeout: 5), app.debugDescription)
        water.tap()
        XCTAssertTrue(app.buttons["today.waterSettings"].waitForExistence(timeout: 5), app.debugDescription)
    }

    @MainActor
    private func dock(in app: XCUIApplication) -> XCUIElement {
        app.descendants(matching: .any).matching(identifier: "context.dock").firstMatch
    }

    @MainActor
    private func selectTab(_ module: String, in app: XCUIApplication) {
        let dock = dock(in: app)
        XCTAssertTrue(dock.waitForExistence(timeout: 5), app.debugDescription)
        let tab = dock.buttons["module." + module]
        XCTAssertTrue(tab.waitForExistence(timeout: 5), app.debugDescription)
        tab.tap()
    }

    @MainActor
    private func openProgress(_ section: String, in app: XCUIApplication) {
        selectTab("dashboard", in: app)
        let segment = app.segmentedControls.buttons[section]
        XCTAssertTrue(segment.waitForExistence(timeout: 5), app.debugDescription)
        if !segment.isSelected { segment.tap() }
    }

    @MainActor
    func launch(demo: Bool = false, theme: String = "dark", textSize: String? = nil,
                        longJournal: Bool = false, arguments: [String] = [], locale: String = "es_MX",
                        language: String = "es") -> XCUIApplication {
        let target = ProcessInfo.processInfo.environment["NUTRI_UI_TEST_APP_BUNDLE"]
        let app = target.map { XCUIApplication(bundleIdentifier: $0) } ?? XCUIApplication()
        app.launchArguments = ["-AppleLanguages", "(\(language))", "-AppleLocale", locale,
                               "-nutri.loginLanguage", "es", "-nutri.theme", theme]
        app.launchArguments.append(demo ? "--ios-ui-demo" : "--ios-ui-login")
        app.launchArguments += arguments
        if longJournal { app.launchArguments.append("--ios-ui-long-journal") }
        if let textSize {
            app.launchArguments += ["-UIPreferredContentSizeCategoryName", textSize]
        }
        app.launch()
        return app
    }

    @MainActor
    private func capture(_ name: String) {
        let attachment = XCTAttachment(screenshot: XCUIScreen.main.screenshot())
        attachment.name = name
        attachment.lifetime = .keepAlways
        add(attachment)
    }
}

extension NutriUITests {
    @MainActor
    func testTodayAndBodyControlsHaveAccessibleDescriptions() throws {
        let app = launch(demo: true)
        XCTAssertTrue(dock(in: app).buttons["module.today"].waitForExistence(timeout: 10))
        try XCTContext.runActivity(named: "Hoy") { _ in
            try app.performAccessibilityAudit(for: .sufficientElementDescription)
        }

        openProgress("Medidas", in: app)
        XCTAssertTrue(app.textFields["body.metric.peso_kg"].waitForExistence(timeout: 10))
        try XCTContext.runActivity(named: "Medidas") { _ in
            try app.performAccessibilityAudit(for: .sufficientElementDescription)
        }

        let measurement = app.descendants(matching: .any)["body.derived.ffm_kg"]
        XCTAssertTrue(measurement.waitForExistence(timeout: 5), app.debugDescription)
        XCTAssertEqual(measurement.label, "Masa libre de grasa")
        XCTAssertEqual(measurement.value as? String, "57.24 kg", measurement.debugDescription)

        let formula = app.buttons.matching(NSPredicate(format: "label BEGINSWITH %@", "Masa libre de grasa = ")).firstMatch
        XCTAssertTrue(formula.waitForExistence(timeout: 5), app.debugDescription)
        let formulaText = formula.label
        formula.tap()
        XCTAssertTrue(app.staticTexts[formulaText].waitForExistence(timeout: 5), app.debugDescription)
    }

    @objc
    @MainActor
    func testEnglishXXXLFoodMicronutrientFavoriteIsReachable() {
        let app = launch(demo: true, textSize: "UICTContentSizeCategoryAccessibilityXXXL", locale: "en_US", language: "en")
        let menu = app.buttons["account.menu"]
        XCTAssertTrue(menu.waitForExistence(timeout: 10))
        menu.tap()
        app.buttons["account.region"].tap()
        let english = app.buttons["region.language.en"]
        XCTAssertTrue(english.waitForExistence(timeout: 5))
        english.tap()
        XCTAssertTrue(app.staticTexts["Language and units"].waitForExistence(timeout: 5))
        app.buttons["sheet.close"].tap()
        XCTAssertTrue(app.buttons["sheet.close"].waitForNonExistence(timeout: 5))

        selectTab("foods", in: app)
        let create = dock(in: app).buttons["context.add"]
        XCTAssertTrue(create.waitForExistence(timeout: 5))
        XCTAssertEqual(create.label, "New food")
        create.tap()
        let editor = app.scrollViews.firstMatch
        let moreMicros = app.buttons["More micros (optional)"]
        catalogReveal(moreMicros, in: app, scroll: editor, maximumDrags: 32)
        moreMicros.tap()

        let nutrient = "B5 Pantothenic acid"
        let field = app.textFields["\(nutrient) (mg)"]
        let favorite = app.buttons["Add to Favorites · \(nutrient)"]
        catalogReveal(field, in: app, scroll: editor, maximumDrags: 32)
        catalogReveal(favorite, in: app, scroll: editor, maximumDrags: 32)
        XCTAssertTrue(field.isHittable)
        XCTAssertEqual(field.label, "\(nutrient) (mg)")
        let visibleLabel = app.staticTexts["\(nutrient) (mg)"]
        XCTAssertGreaterThan(visibleLabel.frame.height, 44, "La etiqueta larga debe ocupar varias líneas en XXXL")
        XCTAssertGreaterThanOrEqual(favorite.frame.width, 44)
        XCTAssertGreaterThanOrEqual(favorite.frame.height, 44)
        XCTAssertFalse(favorite.frame.intersects(field.frame))
        capture("Food micronutrient in English at accessibility XXXL")

        favorite.tap()
        XCTAssertTrue(favorite.waitForNonExistence(timeout: 5))
        let back = app.buttons["Back"].firstMatch
        catalogReveal(back, in: app, scroll: editor, maximumDrags: 32)
        back.tap()
        XCTAssertTrue(create.waitForExistence(timeout: 5))
        create.tap()
        let promoted = app.buttons["Remove from Favorites · \(nutrient)"]
        catalogReveal(promoted, in: app, scroll: editor, maximumDrags: 32)
        XCTAssertTrue(promoted.isHittable)
    }
}
