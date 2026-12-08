#if DEBUG
import Foundation
import NutriCore

func runModuleChecks() async throws {
    func check(_ result: @autoclosure () -> Bool, _ name: String) throws {
        guard result() else { throw FeatureError("Module check failed · " + name) }
    }

    let densityFood: Record = ["id": .string("example"), "name": .string("Leche"), "density_g_ml": .number(1.03)]
    let dryFood: Record = ["id": .string("dry"), "name": .string("Arroz")]
    try check(RecipeIngredient(food: dryFood, amount: "12,5").grams == 12.5 && decimal("250,5") == 250.5 &&
              parseRecipeLine("12,5 g arroz", catalog: [dryFood])?.grams == 12.5,
              "recipe ingredient, cooked weight and pasted quantity accept decimal commas")
    try check(parseRecipeLine("100 ml leche", catalog: [densityFood])?.grams == 103, "recipe paste uses density")
    let dupA: Record = ["id": .string("a"), "name": .string("Arroz, blanco")]
    let dupB: Record = ["id": .string("b"), "name": .string("Arroz, blanco")]
    let ambiguous = recipePasteLine("  Arroz, blanco, 120", catalog: [dupA, dupB])
    try check(ambiguous.line == "  Arroz, blanco, 120" && ambiguous.matches.count == 2 && ambiguous.ingredient == nil,
              "recipe paste preserves ambiguous source and both choices")
    try check(recipePasteLine(ambiguous.line, catalog: [], selected: dupB).ingredient?.grams == 120,
              "recipe paste resolves explicitly selected food")
    let missingDensity = recipePasteLine("  100 ml arroz", catalog: [dryFood])
    try check(missingDensity.line == "  100 ml arroz" && missingDensity.ingredient == nil && missingDensity.matches.count == 1,
              "recipe paste retains volume without density")
    try check(parseRecipeLine("100 ml arroz", catalog: [dryFood]) == nil, "recipe paste rejects volume without density")
    try check(parseRecipeLine("arroz -120 g", catalog: [dryFood]) == nil, "recipe paste rejects negative mass")
    try check(parseRecipeLine("arroz 120 mg", catalog: [dryFood]) == nil, "recipe paste rejects unknown mass units")
    try check(parseRecipeLine("120 g arroz", catalog: [dryFood, dryFood]) == nil, "recipe paste rejects ambiguous catalog match")
    for line in ["100 mg arroz", "100 oz arroz", "1/2 kg arroz", "arroz 1 / 2 kg", "100 tazas arroz", "100 cups arroz", "100 cucharadas arroz", "100 piezas arroz"] {
        try check(parseRecipeLine(line, catalog: [dryFood]) == nil, "recipe paste rejects unsafe quantity: " + line)
    }
    try check(parseRecipeLine("100 arroz", catalog: [dryFood])?.grams == 100 &&
              parseRecipeLine("arroz 100", catalog: [dryFood])?.grams == 100, "recipe paste preserves bare gram quantities")
    try check(recipeCookedEstimate((0.2, "ml"), estimate: 0.2) == nil &&
              recipeCookedEstimate((100, "ml"), estimate: nil) == nil &&
              recipeCookedEstimate((100, "ml"), estimate: 450) == nil &&
              recipeCookedEstimate((100, "ml"), estimate: 103) == 103 &&
              recipeCookedEstimate((250, "g"), estimate: 350) == 250, "typed cooked volume requires density and mass wins")
    try checkCatalogFidelity()

    var demo = DemoData()
    let demoFood = demo.read("foods", [:]).first?.text("id") ?? ""
    let creationID = UUID().uuidString.lowercased()
    let recipePayload: Record = [
        "p_creation_id": .string(creationID), "p_name": .string("Recipe check"),
        "p_cooked_weight_g": .number(160), "p_source": .string("manual"), "p_portions": .array([]),
        "p_items": .array([.object(["food_id": .string(demoFood), "grams": .number(150)])])
    ]
    let firstSave = try demo.rpc("save_recipe_checked", recipePayload)
    let repeatedSave = try demo.rpc("save_recipe_checked", recipePayload)
    try check(!demoFood.isEmpty && firstSave.string == creationID && repeatedSave == firstSave,
              "demo saves a new recipe and retries with the original ID")
    let editorID: Record = ["p_recipe_id": .string(creationID)]
    let originalRecipe = try demo.rpc("recipe_edit_snapshot", editorID)
    let deletedRecipe = try demo.rpc("delete_recipe_with_snapshot", editorID)
    let restored = try demo.rpc("restore_recipe", ["p_snapshot": deletedRecipe.object?["undo"] ?? .null])
    let reopened = try demo.rpc("recipe_edit_snapshot", editorID)
    try check(restored == firstSave && reopened == originalRecipe, "demo undo restores the exact recipe")


    var values = TargetValues()
    values.point["potasio_mg"] = "0"
    values.min["sodio_mg"] = "800"
    values.max["sodio_mg"] = "2000"
    let encoded = try values.encoded()
    try check(encoded.object("micros").number("potasio_mg") == 0, "target explicit zero survives")
    try check(encoded.object("bounds").object("sodio_mg").number("min") == 1500, "target sodium floor")

    let today = Day.date("2026-11-15") ?? Date(timeIntervalSince1970: 0)
    func key(_ offset: Int) -> String { Day.key(addingDays(offset, to: today)) }
    let validRule: Record = ["id": .number(7), "kind": .string("ritmo_alto"), "weeks": .number(2), "value": .number(0.3),
                             "delta_carbs_g": .number(-25), "scope": .array([.string("1")])]
    func phase(rules: Record, goal: String = "volumen", start: Int = -35) -> [Record] {
        (0...6).map { dow in
            ["dow": .number(Double(dow)), "valid_from": .string(key(start)), "goal": .string(goal), "kcal": .number(2000),
             "protein_g": .number(170), "carbs_g": .number(200), "fat_g": .number(55), "rules": .object(rules)]
        }
    }
    func weights(_ recent: Double, _ past: Double) -> [Record] {
        (0...21).map { i in
            ["day": .string(key(-i)), "metrics": .object(["peso_kg": .number(i < 7 ? recent : past)])]
        }
    }
    let totals: [Record] = (0...21).map { ["day": .string(key(-$0)), "kcal": .number(2000)] }
    let p = phase(rules: ["items": .array([.object(validRule)])])
    let proposal = phaseProposal(targets: p, phase: p, body: weights(90, 85), totals: totals, today: today)
    try check(proposal?.rows.first(where: { $0.number("dow") == 1 })?.number("kcal") == 1900, "rule scoped numeric-string Monday")
    try check(proposal?.rows.first(where: { $0.number("dow") == 2 })?.number("kcal") == 2000, "rule preserves unscoped weekday")

    var unconfigured = validRule
    unconfigured["kind"] = .string("ritmo_lento")
    unconfigured["value"] = nil
    let incomplete = phase(rules: ["items": .array([.object(unconfigured)])])
    try check(phaseProposal(targets: incomplete, phase: incomplete, body: weights(90, 85), totals: totals, today: today) == nil, "invalid slow rate skips")
    let cooldown = p + [["dow": .number(1), "valid_from": .string(key(1)), "applied_rule": .string("7 · fixture")]]
    try check(phaseProposal(targets: cooldown, phase: p, body: weights(90, 85), totals: totals, today: today) == nil, "rule cooldown")
    let noRules = phase(rules: [:])
    try check(phaseProposal(targets: noRules, phase: noRules, body: weights(90, 85), totals: totals, today: today) == nil, "no configured rules")
    unconfigured["value"] = .number(0.3)
    let transitionRules: Record = ["transition": .object(["kind": .string("coupled_band")]), "items": .array([.object(unconfigured)])]
    let transition = phase(rules: transitionRules, goal: "deficit", start: -20)
    let fast = phaseProposal(targets: transition, phase: transition, body: weights(80, 84), totals: totals, today: today)
    try check(fast?.rows.isEmpty == true, "transition fast loss triggers review-only proposal")
    try check(phaseProposal(targets: transition, phase: transition, body: weights(80, 80), totals: totals, today: today) == nil, "transition slow loss stays suppressed")

    let post = dashboardPosterior(successes: 2, count: 3)
    try check(abs(post.mean - 0.6) < 1e-12 && abs(post.low - 0.19412044968324355) < 1e-10 &&
              abs(post.high - 0.9324140135114569) < 1e-10, "Bayes matches web Beta oracle")
    let plan = DashboardAskPlan(["date_from": .string("2025-01-01"), "date_to": .string("2030-01-01"),
                                 "nutrients": .array([.string("kcal"), .string("unrecognized"), .string("kcal")])], today: today)
    try check(plan.from == key(-91) && plan.to == key(0) && plan.nutrients == ["kcal", "kcal"] && plan.clamped, "ask planner range, schema and cap")
    let future = DashboardAskPlan(["date_from": .string("2030-01-01"), "date_to": .string("2030-02-01")], today: today)
    try check(future.from == key(0) && future.to == key(0) && !future.clamped, "ask planner limits both future dates to today")
    try checkDashboardCoverage(today: today)
    try checkBodyDraftRecovery()
    try checkJournalFidelity()
    try await checkJournalCatalog()
    try await checkOfflineStore()
    try await checkUncachedBodyCapture()
    print("Nutri module checks passed")
}

@MainActor
private func checkOfflineStore() async throws {
    let root = URL.temporaryDirectory.appendingPathComponent("nutri-offline-checks-" + UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: root) }
    let owner = UUID().uuidString.lowercased(), other = UUID().uuidString.lowercased()
    func auth(_ owner: String) throws -> AuthSession {
        let value: Record = ["access_token": .string("fixture"), "refresh_token": .string("fixture"), "expires_in": .number(3600),
                             "user": .object(["id": .string(owner), "email": .string("offline@nutri.invalid")])]
        return try JSONDecoder().decode(AuthSession.self, from: JSONEncoder().encode(value))
    }
    let cache = try AccountCache(root: root, owner: owner)
    try cache.write("today.catalog.v1", [JournalCatalog(foods: [], recipes: [], nutrients: []).snapshot])
    try cache.write(AccountCache.key("meal_labels", ["owner": "eq." + owner]), [])
    let day = "2026-12-07"
    try cache.write(AccountCache.key("entry_nutrients", Store.entriesQuery(day)), [])
    let store = Store(offlineFixture: try auth(owner), root: root)
    let food = try await store.insert("foods", ["name": .string("Offline fixture"), "kcal": .number(100)])
    let label = try await store.insert("meal_labels", ["name": .string("Offline label")])
    _ = try await store.update("foods", ["id": "eq." + food.text("id")], ["name": .string("Edited fixture")])
    try await store.patchPrefs(["units": .string("us")])
    let entry: Record = ["id": .string(UUID().uuidString.lowercased()), "food_id": food["id"] ?? .null,
                         "meal_label_id": label["id"] ?? .null, "day": .string(day), "grams": .number(50)]
    try store.addEntry(entry, row: entry.merging(["kcal": .number(50)]) { _, new in new })

    let reopened = Store(offlineFixture: try auth(owner), root: root)
    let updated = try await reopened.read("foods", ["id": "eq." + food.text("id")])
    let labels = try await reopened.activeLabels()
    let dayRows = try await reopened.read("entry_nutrients", Store.entriesQuery(day))
    guard reopened.pending == 5, updated.first?.text("name") == "Edited fixture", reopened.units == "us",
          labels.first?.text("id") == label.text("id"), dayRows.first?.text("id") == entry.text("id"), dayRows.first?.number("kcal") == 50 else {
        throw FeatureError("Offline store failed to restore locally edited food, label, preferences and entry.")
    }
    let different = Store(offlineFixture: try auth(other), root: root)
    guard different.pending == 0 else { throw FeatureError("Offline store exposed another account’s queue.") }
    do {
        _ = try await different.read("entry_nutrients", Store.entriesQuery(day))
        throw FeatureError("Offline store represented an unopened day as empty.")
    } catch let error as NutriError where error.code == "LOCAL_CACHE_MISS" {}
}


@MainActor
private func checkUncachedBodyCapture() async throws {
    let root = URL.temporaryDirectory.appendingPathComponent("nutri-body-capture-" + UUID().uuidString)
    defer { try? FileManager.default.removeItem(at: root) }
    let owner = UUID().uuidString.lowercased()
    let auth = try JSONDecoder().decode(AuthSession.self, from: Data("""
    {"access_token":"fixture","refresh_token":"fixture","expires_in":3600,"user":{"id":"\(owner)"}}
    """.utf8))
    let day = Day.key(.now)
    let query = ["day": "eq." + day]
    let store = Store(offlineFixture: auth, root: root)
    do {
        _ = try await store.read("body_metrics", query)
        throw FeatureError("Unseen body day must not look confirmed empty.")
    } catch let error as NutriError where error.code == "LOCAL_CACHE_MISS" { store.report(error) }
    guard store.errorMessage == nil else { throw FeatureError("Unseen body day must not present a global alert.") }
    _ = try await store.captureUncachedBody(day, metrics: [:], note: .null)
    guard store.pending == 0 else { throw FeatureError("Clearing unseen values must not enqueue a deletion or insert.") }
    let captured = try await store.captureUncachedBody(day, metrics: ["peso_kg": .number(72)], note: .null)
    let reopened = Store(offlineFixture: auth, root: root)
    let provisional = try await reopened.read("body_metrics", query).first
    let history = try await reopened.read("body_metrics", Store.bodyHistoryQuery())
    let queued = try RecordOutbox(directory: root, owner: owner).operations
    guard let capture = queued.first, let provisional, let captured, reopened.pending == 1,
          provisional.text("id") == captured.text("id"), history.first?.object("metrics").number("peso_kg") == 72,
          capture.bodyCaptureRequest == ["p_id": captured["id"] ?? .null, "p_day": .string(day), "p_metrics": .object(["peso_kg": .number(72)]), "p_note": .null] else {
        throw FeatureError("Cold capture must survive restart with a sparse body RPC and appear in local history.")
    }

    let filter = try Store.bodyRecordFilter(provisional, fields: ["metrics"])
    guard let edited = try await reopened.update("body_metrics", filter, ["metrics": .object(["peso_kg": .number(73)])]).first else {
        throw FeatureError("Cold capture cannot be edited before it synchronizes.")
    }
    _ = try await reopened.update("body_metrics", Store.bodyRecordFilter(edited, fields: ["metrics"]),
                                  ["metrics": .object(["peso_kg": .number(73), "cintura_cm": .number(89)])])
    let remoteID = UUID().uuidString.lowercased()
    let remoteMetrics: Record = ["peso_kg": .number(72), "grasa_pct": .number(24), "cintura_cm": .number(80)]
    let remote: Record = ["id": .string(remoteID), "owner": .string(owner), "day": .string(day), "metrics": .object(remoteMetrics),
                          "note": .string("Conservar"), "photo_paths": .array([.string(owner + "/fixture.jpg")])]
    try reopened.acknowledgeBodyFixture(capture, row: remote)
    let rebased = try RecordOutbox(directory: root, owner: owner).operations
    let visible = try await reopened.read("body_metrics", query).first
    let expectedMetrics = remoteMetrics.merging(["peso_kg": .number(73)]) { _, new in new }
    guard rebased.count == 2, rebased.first?.filter["id"] == "eq." + remoteID,
          rebased.first?.expected == ["metrics": .object(remoteMetrics)], rebased.first?.body?.object?.object("metrics") == expectedMetrics,
          rebased.last?.failure != nil, visible?.text("id") == remoteID, visible?.object("metrics") == expectedMetrics,
          visible?["note"] == remote["note"], visible?["photo_paths"] == remote["photo_paths"] else {
        throw FeatureError("Follow-up edits must use the real ID, keep untouched data and refuse a conflicting unseen field.")
    }
}

#endif
